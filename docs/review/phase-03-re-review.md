### Verdict
APPROVE WITH FIXES
The Medium finding (a doctor holding `APPOINTMENT_ASSIGN` could book a patient into their own slot) is fixed and tested, and fix items 3 to 10 are in the code. `./gradlew test --rerun` passed: 134 tests, 0 failures, 0 errors, 0 skipped, including all 10 tests in `ReviewFixesTest`.
Two things are still open. Nobody has confirmed that `docker compose up` works with the new Dockerfile; only the Dockerfile changed and no result is recorded. The new patient row lock uses `FOR UPDATE`, which can deadlock with holiday closing and slot offers (Low; those deadlocks now return a 409 instead of a 500).

### Done correctly
- **Fix 1, no self-assignment.** `refuseSelfAssignment` (`src/main/kotlin/com/ta3afi/booking/AppointmentService.kt:93-98`) runs before `book` in `bookAsManager` (`:84`) and before `reassign` in `assign` (`:245`). Referral approval, the other way to call `reassign`, is MANAGER-only (`sessions/SessionControllers.kt:155`).
  - Test: `ReviewFixesTest` "a doctor with APPOINTMENT_ASSIGN cannot book or move a patient into their own slot...". It checks 403 on manager-booking and on assignment, that no appointment row was created, that the doctor_id did not change, 403 on the health profile, and that the grant still works for another doctor's slot (201).
- **Fix 3, one complaint scope.** Sessions use `complaints WHERE patient_id AND doctor_id` (`sessions/SessionService.kt:215-216`). Plans use the same predicate (`sessions/PlanService.kt:290`).
- **Fix 4, cancelling an OFFERED waiting-list entry.** `WaitingListService.cancel` locks the entry, sets it CANCELLED, then calls `offers.offerFreedSlot` when it was OFFERED (`booking/WaitingListService.kt:142-150`). The entry is already CANCELLED when the offer runs, so the leaving patient is not picked again. Test: "leaving the waiting list while holding an offer passes the slot on".
- **Fix 5, patient row lock.** `lockPatient` runs in `book` before the slot lock and the busy check (`AppointmentService.kt:106`, `:147-149`), and in `reassign` (`:256`). Test: "one patient cannot get two overlapping appointments by booking at the same moment" expects `[201, 409]`.
- **Fix 6, lock failures.** `PessimisticLockingFailureException` maps to 409 `concurrent-update` (`common/error/GlobalExceptionHandler.kt:36-38`), with en and ar messages (`messages.properties:184-185`, `messages_ar.properties:184-185`). This covers PostgreSQL deadlocks (40P01) and lock timeouts (55P03).
- **Fix 7, no notes in write responses.** `start`, `updateNotes` and `complete` all pass `withNotes = false` (`SessionService.kt:127,134,142,155`). Notes come back only from `get` (`:159-166`), which is logged with `@SensitiveRead`. Test: the "refused reads..." test asserts `clinicalNotes` is null on all three write responses.
- **Fix 8, push after commit.** Push now uses `registerSynchronization(afterCommit)` when synchronization is active, and is sent at once otherwise (`common/notification/NotificationInbox.kt:52-64`).
  - The jobs (`ReminderService.run`, `SlotOfferService.expireOffers`, the `PlanService.run` adherence job) are `@Transactional`, so their pushes now go out only after the whole job commits. That is better than before.
  - `pushTo` catches errors per device, so a failing push never breaks the commit.
  - Test: "a push is sent only after the transaction commits" checks both rollback (no push, no row) and commit (one push).
- **Fix 9, new tests.** Manager and granted-user cancel, moving a REASSIGN_NEEDED appointment after a holiday (the holiday slot stays CLOSED), the assistant list hiding `price`, `paymentStatus` and the condition, no sensitive-log row for a stranger on sessions, plans, metrics, history and adherence, and an expired offer returning 409 `offer-expired`. All are in `src/test/kotlin/com/ta3afi/booking/ReviewFixesTest.kt` and all assert real behaviour.
- **Fix 10, schema-contract test and ADRs.** "the columns the JDBC code relies on exist in the V3 tables" (`ReviewFixesTest.kt:216-239`). ADR-051 to ADR-054 are in `docs/decisions.md:183-193`, and ADR-037, ADR-039 and ADR-041 are listed as waiting for the product owner (`:195-196`).
- **Migrations.** None changed since f2ec22a (`git log -- src/main/resources/db/migration/`). There is no V6.

### Missing or different
| requirement | status | evidence | suggested fix |
|---|---|---|---|
| Fix 2 / DoD: `docker compose up` with the image built inside Docker | Partial (not verified) | Only `Dockerfile:7-8` changed (`-Dorg.gradle.jvmargs=-Xmx1g`, in-process Kotlin compile). Nothing in README, decisions or review files records a successful build or a healthy stack | Run `docker compose up -d --build`, confirm the app is healthy, and record the result (with the Colima memory size) in the README or the phase report |
| ADR-052 text: "Locks are taken patient, then slots in id order" | Different (documentation) | Each path still uses its own order. `reassign`: appointment, then patient, then slots (`AppointmentService.kt:253-257`). `cancel`: appointment, then slot (`:214,222`). `closeRange`: slots, then appointments (`ScheduleService.kt:208-217`). The 409 mapping limits the damage | Make ADR-052 describe the real order and say that cross-path deadlocks are possible and return 409 |
| ADR-041 manager and complaint scope | Open (product decision, not a defect) | `docs/decisions.md:146,196` | Product owner sign-off |
| ADR-039 patient self-reads not logged | Open (product decision) | `docs/decisions.md:138,196` | Product owner sign-off |
| ADR-037 JDBC instead of JPA entities | Open (product decision) | `docs/decisions.md:131,196` | Product owner sign-off |
| Leave approval closes slots (rule 6, leave part) | Deferred to Phase 4 (unchanged) | `docs/decisions.md:179` | Phase 4 |

### Security findings
| severity | issue | evidence | fix |
|---|---|---|---|
| Low | The new patient lock is `SELECT ... FOR UPDATE` on `users`. That mode conflicts with the `FOR KEY SHARE` lock PostgreSQL takes for every foreign-key insert that references the patient (notifications, events, audit rows). This creates new deadlock cycles. Example: `closeRange` holds slot S and inserts a notification for patient P, while `book` for P holds the P row and waits for slot S. Another: `cancel` holds slot S and `offerFreedSlot` notifies candidate Q, while Q is booking S. A deadlock aborts one side with 409, so a holiday creation or a cancel can fail at random under load. It also blocks every FK insert for that patient while a booking runs | `AppointmentService.kt:147-149`; `ScheduleService.kt:208-223`; `WaitingListService.kt:55,82` | Use `SELECT 1 FROM users WHERE id = :p FOR NO KEY UPDATE`. It still serializes one patient's bookings but does not conflict with FK key-share locks |
| Low | The `booked_via` flag comes from the client (carried over from the first review, not addressed) | `AppointmentService.kt:74` | Accept as analytics-only, or derive it on the server |

No regressions found in authorization, hashing of codes and tokens, logging of secrets, or Problem Details. The new handler returns a fixed code with no exception text (`GlobalExceptionHandler.kt:37-38`).

### Test gaps
- **Fix 6 is untested.** No test drives a deadlock or a lock timeout to the 409 `concurrent-update` response.
- **Fix 3 has no test for the unified scope itself.** Both complaint tests insert a complaint about the same appointment or plan being read (`ClinicalFlowTest.kt:107`, `:209`). Nothing shows that a complaint on a different appointment of the same doctor and patient now unlocks session metrics, or that a complaint by another patient, or against another doctor, does not.
- **The waiting-list cancel test does not check its starting state.** It never asserts that w1's entry was OFFERED before w1 leaves (`ReviewFixesTest.kt:68-73`). If the offer had gone to w2 directly, the test would still pass without exercising the fix. Assert w1's status is OFFERED first.
- **The overlapping-booking concurrency test depends on timing.** With two threads it can also pass without the lock when the requests do not really overlap. It is useful, but does not prove the lock.
- **The schema-contract test uses a hand-written column list** (`ReviewFixesTest.kt:218-234`). It does not follow the SQL in the services, so a new column used in code but missing from the list would not be caught.
- **No test that a push is sent at once when there is no transaction** (the `else` branch at `NotificationInbox.kt:61-63`).
- **Carried over from the first review:** no test that the OpenAPI docs include the Phase 3 endpoints.

### Could not verify
- **That `docker compose up --build` works with the new Dockerfile.** Building images changes container state, which this review is not allowed to do, and no recorded result exists.
- **That Postgres deadlocks really reach the client as `PessimisticLockingFailureException`.** This holds by Spring's standard translation of SQLSTATE 40P01 and 55P03. No test exercises it, and the JPA (`UserRepository`) path was not checked.
- **That a push sent after commit reaches FCM.** Only the capturing and logging fake exists.

### Fix list for the implementer
1. Build the image inside Docker, run `docker compose up -d --build`, confirm the app is healthy, and record the result (Colima memory, build time) in the README or the phase report.
2. Change `lockPatient` in `AppointmentService.kt:148` from `FOR UPDATE` to `FOR NO KEY UPDATE`, so it no longer conflicts with FK key-share locks from notification and event inserts.
3. Add a test that the 409 `concurrent-update` mapping works, for example by throwing `CannotAcquireLockException` from a mocked service, or by setting `SET lock_timeout` while another transaction holds a slot row.
4. In `ReviewFixesTest` "leaving the waiting list while holding an offer passes the slot on", assert that w1's entry is OFFERED before w1 leaves.
5. Add a test that a manager's session view shows metrics when a complaint exists on a different appointment of the same doctor and patient, and does not when the only complaint is against another doctor.
6. Update ADR-052 in `docs/decisions.md` to describe the real lock order of `book`, `reassign`, `cancel` and `closeRange`, and to state that cross-path deadlocks return 409.
7. Get product-owner sign-off on ADR-037, ADR-039 and ADR-041 and record it in `docs/decisions.md` (open product decisions, not defects).
