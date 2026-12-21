### Verdict
APPROVE WITH FIXES
The phase requirements are implemented and tested. The double-booking guard, the per-role visibility rules, AES-GCM encryption of medical columns and the reminder chain are all backed by real assertions. I reran the suite with `./gradlew test --rerun`: 124 tests, 0 failures, 0 errors, 0 skipped.
Before sign-off, fix one Medium issue: `APPOINTMENT_ASSIGN` lets a doctor make themselves the "treating doctor" of any patient. Also get product sign-off on ADR-037, ADR-039 and ADR-041, and verify `docker compose up` (the implementer says the image build failed).

### Done correctly
- **Migrations unchanged.** `git diff HEAD` shows no change under `src/main/resources/db/migration/`, and the last commit touching them is f2ec22a (Phase 1). There is no V6. The SQL uses real V2–V4 columns (`leave_requests.requester_id/start_date/end_date`, `doctor_assistants.unassigned_at`, `branch_settings.reminder_lead_hours`).
- **Double booking (rule 5).**
  - The slot row is locked `FOR UPDATE`, its OPEN status is checked, the appointment is inserted and the slot is set BOOKED, all in one transaction (`booking/AppointmentService.kt:95-119`, `:139-143`, `:146`).
  - `uq_appointments_live_slot` is the backstop, mapped to 409 (`:115-117`).
  - Tests: `BookingConcurrencyTest` "eight patients racing for one slot produce exactly one appointment" (asserts one 201, seven 409, one live row) and "the database itself refuses a second live appointment...".
- **Equipment (rule 4).** The status must be AVAILABLE, the sum of overlapping quantities must stay within `total_count`, and equipment rows are locked in id order (`AppointmentService.kt:172-190`). Tests: "the last device cannot be reserved twice at overlapping times" and "broken or fully used equipment blocks the booking".
- **Equipment management.** Managing equipment needs MANAGER or `EQUIPMENT_MANAGE` (`BookingControllers.kt:109-121`; the evaluator lets MANAGER through at `permissions/Ta3afiPermissionEvaluator.kt:35`). Tests: `BookingFlowTest` "only managers or granted assistants manage equipment" and the matrix test "grantable permissions open exactly their endpoints".
- **Holidays (rule 6, holiday part).**
  - Slot generation skips holidays and approved leave (`ScheduleService.kt:153-164`).
  - Creating a holiday closes OPEN and BOOKED slots and moves not-started appointments to REASSIGN_NEEDED (`ScheduleService.kt:207-230`).
  - Booking also refuses a holiday day (`AppointmentService.kt:154-156`).
  - Tests: "a holiday closes the day's slots and moves booked appointments to reassignment" and "generation skips holidays and approved leave".
- **Slots in branch timezone.** Slots are generated in the branch's timezone with `ON CONFLICT DO NOTHING`, which also covers the exclusion constraint (`ScheduleService.kt:169-182`). Test: "a doctor schedule generates slots in branch time...".
- **Cancelling frees the slot and offers it to the waiting list.** See `AppointmentService.kt:204-207`. The offered slot is held for that patient (`:151-153`, `ScheduleService.kt:273-275`) and offers expire under ShedLock (`ReminderService.kt:87-92`). Tests: "cancelling frees the slot at once..." and "a cancelled slot is offered to the waiting list...".
- **Manager assign and reassign.** `AppointmentService.kt:226-265`. Test: "a manager reassigns an appointment, a plain doctor cannot, a granted assistant can".
- **Suggestions.** A rule-based matcher sits behind the `DoctorMatcher` interface, never books and never stores the condition text (`SuggestionService.kt:19-107`). Test: "suggestions rank doctors...and never book".
- **Clinical notes.**
  - Encrypted with AES-256-GCM, a random IV per value, and row and column bound as authenticated data (`common/crypto/FieldCipher.kt`).
  - Only the author reads them (`SessionService.kt:164`, `:183`).
  - Tests: `ClinicalFlowTest` "clinical notes are encrypted, visible only to the treating doctor, and every read is logged" and "patient history spans doctors but notes stay with their author".
- **Health profile.** Encrypted, readable only by a treating doctor, and each read is logged (`ClinicalServices.kt:56-97`). Test: "the health profile is encrypted and only the patient and a treating doctor can read it". It checks a stranger doctor, the manager, the assistant and another patient, and that a stranger's attempt is not logged.
- **Plans, steps, completions, adherence.**
  - Code: `PlanService.kt`. Completions are idempotent through `client_uuid`, with a cross-user reuse check (`PlanService.kt:269-277`).
  - Adherence math: `AdherenceCalculatorTest`.
  - Reminders go to both patient and doctor at most once in 20 hours (`PlanService.kt:333-370`). Test: "missed steps remind the patient and the doctor once".
- **Metrics, referrals, doctor stats.**
  - Metrics: `SessionService.kt:252-323`.
  - Referrals: a doctor proposes; only a manager approves, with an optional move of the appointment to the new doctor in the same transaction (`ClinicalServices.kt:151-216`).
  - Doctor stats: `ClinicalServices.kt:257-280`.
  - Tests: the referral and stats tests in `ClinicalFlowTest`.
- **Assistant visibility.**
  - Scope is the linked doctor's appointments only (`AppointmentService.kt:323`).
  - No condition text and no price (`:342-344`).
  - Refused on every clinical endpoint by `@PreAuthorize` (`SessionControllers.kt`) plus `PlanService.kt:225,240,254`.
  - Tests: `BookingFlowTest` "a patient books a slot and every role sees exactly what it may" and `Phase3SecurityMatrixTest`.
- **Manager visibility.**
  - Session `manager_summary` only; metrics only with a complaint; never the notes (`SessionService.kt:199-208`).
  - Plan header and adherence only; steps only with a complaint (`PlanService.kt:288-311`).
  - Tests check both the complaint and no-complaint cases.
- **Doctors never learn a complaint exists.** `complaintOnFile` is computed only for managers (`SessionService.kt:201`, `PlanService.kt:290`).
- **Sensitive-access logging.** The `@SensitiveRead` aspect writes after a successful return (`common/audit/SensitiveRead.kt:38-52`). The doctor's condition read is logged too (`AppointmentService.kt:287`). Tests assert the count goes up for the doctor and the manager.
- **QR arrival.** Records the arrival with server time, is idempotent, and returns only who, when and which device (`ArrivalAndDirectory.kt:51-81`). QR resolution is branch-checked and rate-limited (`qr/QrService.kt:47-58`). Test: "scanning a patient's QR records the arrival and shows the assignment only".
- **Reminder chain.** First reminder, second reminder, then UNCONFIRMED with a notice to managers. Each stage claims its rows with one `UPDATE ... RETURNING`, under ShedLock (`ReminderService.kt:35-100`). Tests: `ReminderJobTest`, both cases, including "running again never sends the same reminder twice" and the CONFIRM,CANCEL push payload.
- **ShedLock everywhere.** Every `@Scheduled` method has `@SchedulerLock` (checked by grep in `booking/ReminderService.kt` and `sessions/PlanService.kt:376`).
- **Authorization on every endpoint.** Every new controller method has `@PreAuthorize`. Test: `Phase3SecurityMatrixTest` covers 4 roles plus no token on all 55 Phase 3 endpoints.
- **No client sort.** `ORDER BY` is fixed on the server, and page size is capped at 100 (`common/persistence/SqlSupport.kt:28-42`, `application.yml:27`).
- **No secrets.** None hardcoded. The `.env.example` placeholder is not valid base64, so `FieldCipher` refuses to start with it (`FieldCipher.kt:23-24`). The test key exists only in test config. Job logs print counts only.

### Missing or different
| requirement | status | evidence | suggested fix |
|---|---|---|---|
| DoD: `docker compose up` runs the whole system | Could not confirm (implementer's own report says the in-Docker image build failed) | implementer report; no compose run done | Build the image inside Docker (raise the Colima memory or the Gradle JVM heap in the Dockerfile) and confirm `docker compose up` reaches healthy |
| "Every read of medical data is logged" | Partial | A patient reading their own data is skipped (`SensitiveRead.kt:50`; ADR-039). Decrypted notes returned by `start`, `updateNotes` and `complete` are not logged (`SessionService.kt:127,142,155`) | Get product sign-off on the self-read exclusion; log or drop the notes in write responses |
| Manager sees "full details only when a complaint exists" | Different (ADR-041) | Notes are never shown to the manager even with a complaint (`SessionService.kt:204`). Plans unlock on any complaint between that doctor and patient (`PlanService.kt:290`); sessions only on a complaint about that appointment (`SessionService.kt:214-215`) | Product sign-off; make the two unlock rules consistent |
| Stack: Spring Data JPA, entities validated by `ddl-auto: validate` | Different (ADR-037) | Booking and sessions use `JdbcClient` with no entities, so `validate` does not check the V3 tables | Accept with sign-off; optionally add a schema-contract test |
| Approving leave closes slots (rule 6, leave part) | Missing (Phase 4 per ADR open items) | `SlotService.closeRange` exists but nothing calls it for leave | Phase 4 |
| Waiting list: a cancelled offer passes to the next patient | Partial | Leaving the list while OFFERED (`WaitingListService.kt:142-146`) does not call `offerFreedSlot`; only decline does (`:167`) | Call `offers.offerFreedSlot` when an OFFERED entry is cancelled |

### Security findings
| severity | issue | evidence | fix |
|---|---|---|---|
| Medium | A doctor granted `APPOINTMENT_ASSIGN` can book any patient of the branch into their own slot through manager-booking, then counts as "treating" and can read that patient's health profile, history and metrics and create plans. A booked-only, not-yet-attended appointment is enough | `BookingControllers.kt:155-159` (ASSIGNER), `AppointmentService.kt:81-86`, `TreatingDoctors.isTreating` `SessionService.kt:40-42` (counts BOOKED appointments) | In `bookAsManager` and `assign`, refuse when the actor is a DOCTOR and the target slot's doctor is the actor (or limit `APPOINTMENT_ASSIGN` to non-doctors). Optionally exclude appointments where `booked_by = doctor_id` from `isTreating` |
| Low | One patient booking two overlapping slots at the same time can get both; the patient-busy check is not serialized (different slot rows are locked) | `AppointmentService.kt:157-165` | At the start of `book`, lock the patient row (`SELECT 1 FROM users WHERE id=:p FOR UPDATE`) |
| Low | Opposite lock order between cancel/reassign (appointment then slot) and `closeRange` (slot then appointment) can deadlock. No handler maps the deadlock error, so the client gets a generic 500 | `AppointmentService.kt:197-205`, `:235-248`; `ScheduleService.kt:208-217`; no `DeadlockLoser`/`CannotAcquireLock` handling in `common/error` | Lock in one order (slot first) or retry; map the lock errors to 409 |
| Low | Push notifications are sent inside the database transaction, so a rollback after a push leaves a sent push for a change that never happened | `common/notification/NotificationInbox.kt:48-63`, called from transactional services | Send push after commit (`TransactionSynchronization.afterCommit` or `@TransactionalEventListener`) |
| Low | `booked_via = PATIENT_AI_SUGGESTION` comes from a client flag | `AppointmentModels.kt:22`, `AppointmentService.kt:74` | Accept as analytics-only, or derive it on the server |

None found for: role chosen by the client, OTPs, codes or tokens in logs, stack traces to clients, hardcoded secrets.

### Test gaps
- No test that a doctor with `APPOINTMENT_ASSIGN` cannot gain treating-doctor access (the Medium finding above).
- No concurrency test for one patient booking two overlapping slots.
- Cancel is tested only as a patient (`BookingFlowTest` "cancelling frees the slot..."). The manager cancel and the granted doctor or assistant cancel (ADR-050 manager-shaped response) are untested.
- Reassigning a REASSIGN_NEEDED appointment after a holiday is untested. The holiday test stops at the status check.
- Waiting list: no test for leaving the list while OFFERED, or for accepting after expiry (`offer-expired`).
- The assistant list view (`GET /appointments` as the linked assistant) is untested for leaking `price`, `paymentStatus` or the condition. Only the single read is checked (`BookingFlowTest.kt:58-62`).
- No test that `sensitive_access_log` stays empty when a read is refused for sessions, plans or metrics. It is only checked for the health profile (`ClinicalFlowTest.kt:143`).
- In the security matrix, allowed roles pass on any of 200/201/204/400/404/409 against random ids. That proves the role gate only; data-level rules rely on the flow tests above.
- No test checks the OpenAPI docs include the Phase 3 endpoints.

### Could not verify
- That `docker compose up` brings the whole system up. I did not run containers (read-only review), and the implementer reports the in-Docker image build failed.
- Which runs first, the `@SensitiveRead` aspect or the `@Transactional` interceptor: both use `LOWEST_PRECEDENCE`. Either order writes the log row, but whether the log and the read are atomic could not be confirmed.
- Production behaviour of push through FCM: only the logging fake exists.

### Decisions (ADR-036 to ADR-050)
- **036 (slot lock plus unique index):** Agree.
- **037 (JDBC instead of JPA for booking and sessions):** Acceptable technically. It bends the "Spring Data JPA / entities validated" rule in core rules sections 1 and 7, so it needs sign-off.
- **038 (AES-GCM with row and column as authenticated data):** Agree.
- **039 (`@SensitiveRead` aspect; patient self-reads not logged):** The aspect is fine. Skipping self-reads bends "every read is recorded"; needs sign-off.
- **040 ("treating doctor" = live or completed appointment):** Agree, but it enables the Medium finding together with 050.
- **041 (visibility per role):** Reasonable reading; it is already flagged for sign-off. Unify the complaint scope used for plans and for sessions.
- **042 (slots generated in branch time, never deleted):** Agree.
- **043 (holiday closes the day; booked appointments go to a manager):** Agree.
- **044 (waiting list holds an offered slot):** Agree. Fix the gap when an OFFERED entry is cancelled.
- **045 (three claimed reminder stages):** Agree.
- **046 (rule-based matcher behind `DoctorMatcher`):** Agree.
- **047 (any assistant of the branch can scan):** Agree.
- **048 (adherence formula):** Agree.
- **049 (referral approval can move the appointment):** Agree.
- **050 (granted users get the manager-shaped view):** Agree on the view, but add the self-assignment guard.

The open items (`appointment_readiness`, `assistant_tasks`) are not in the Phase 3 scope, so no product rule is broken.

### Fix list for the implementer
1. In `AppointmentService.bookAsManager` and `assign`, return 403 when the caller's role is DOCTOR and the target slot's `doctor_id` is the caller. Add a test where a doctor with `APPOINTMENT_ASSIGN` books an unrelated patient into their own slot and is refused, and still gets 403 on `/patients/{id}/health-profile`.
2. Get `docker compose up` working end to end with the image built inside Docker, and record the result.
3. Get product sign-off on ADR-041 (manager plus complaint scope) and ADR-039 (self-reads not logged). Make the plan and session complaint checks use the same scope.
4. In `WaitingListService.cancel`, when the cancelled entry was OFFERED, call `offers.offerFreedSlot(offered_slot_id)`. Add a test.
5. In `AppointmentService.book`, lock the patient's `users` row `FOR UPDATE` before the patient-busy check. Add a concurrency test with one patient and two overlapping slots.
6. Make the lock order consistent (slot before appointment) in `cancel` and `reassign`, or map `CannotAcquireLockException`/`DeadlockLoserDataAccessException` to a 409 Problem Detail.
7. Either stop returning decrypted `clinicalNotes` from `start`, `updateNotes` and `complete`, or log those reads with `@SensitiveRead`.
8. Move push sending in `NotificationInbox.notify` to after commit.
9. Add tests for: manager cancel and granted-user cancel; reassigning a REASSIGN_NEEDED appointment; the assistant's `GET /appointments` list hiding price, payment status and condition; no sensitive-log row on refused session, plan and metrics reads; accepting an expired waiting-list offer.
10. Record ADR-037 sign-off. Optionally add a test that checks the JDBC column lists against `information_schema` for the V3 tables.
