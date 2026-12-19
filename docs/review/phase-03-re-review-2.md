### Verdict
APPROVE WITH FIXES
All six code and doc items from the fix list in `docs/review/phase-03-re-review.md` are in the code, and I reran the full suite (`./gradlew test --rerun`): 137 tests, 0 failures, 0 errors, 0 skipped. Nothing is blocking. What's left is low severity: ADR-052 leaves out one deadlock pair, the 55P03 (lock timeout) mapping can't fire in production because no `lock_timeout` is set, and the lock-timeout test calls the handler directly instead of going through an HTTP request.

### Done correctly
- **Fix 1, Docker build.** `Dockerfile:8` builds the app inside Docker with `--no-daemon -Dorg.gradle.jvmargs=-Xmx1g -Pkotlin.compiler.execution.strategy=in-process bootJar -x test`. `README.md:49-51` ("Docker build memory") records the result: 1.9 GiB Colima VM, healthy in about 2.5 min with cached layers and about 4 min from scratch. There is no `gradle.properties`, so nothing the Dockerfile should copy is missing. I did not run the Docker build myself (see Could not verify).
- **Fix 2, patient lock.** `src/main/kotlin/com/ta3afi/booking/AppointmentService.kt:149-151` now uses `SELECT 1 FROM users WHERE id = :p FOR NO KEY UPDATE`. That lock does not conflict with the key-share locks taken by inserts into notifications and events (`NotificationInbox.notify` inserts `notifications.user_id`), so the problem the earlier report raised is gone.
- **Fix 3, lock failures answer 409.** `src/main/kotlin/com/ta3afi/common/error/GlobalExceptionHandler.kt:36-38` maps `PessimisticLockingFailureException` to 409 `concurrent-update`. Lines 44-50 map `UncategorizedSQLException` with SQLSTATE in `RETRYABLE_SQL_STATES = setOf("40P01","55P03")` (line 109) to 409 too. Any other SQLSTATE, or a null SQLException (`?.sqlState` is null-safe), goes to `handleUnexpected` (lines 101-106): it logs server-side and returns 500 `internal` without leaking SQL text. The English and Arabic messages exist (`messages.properties:184-185`, `messages_ar.properties:184-185`). The test `ReviewFixesTest` "a real lock timeout is answered as 409 concurrent-update" (lines 274-307) creates a real 55P03 with two transactions and `SET LOCAL lock_timeout = '300ms'`. It confirms Spring really throws `UncategorizedSQLException` for it, and that the handler returns 409 with code `concurrent-update`.
- **Fix 4, waiting list.** "leaving the waiting list while holding an offer passes the slot on" now checks that w1's entry is `OFFERED` before w1 leaves (`ReviewFixesTest.kt:73`).
- **Fix 5, complaint scope.** The test "a manager sees session metrics for a complaint on another appointment of the same doctor and patient, not for another doctor" (`ReviewFixesTest.kt:246-271`) checks both sides:
  - A complaint against another doctor gives `complaintOnFile=false` and `metrics` null.
  - A complaint on a different appointment of the same doctor and patient gives `complaintOnFile=true` and 1 metric.
  - This matches the query in `SessionService.kt:215-216`, which matches on `patient_id` and `doctor_id` only.
- **Fix 6, ADR-052.** I checked the lock orders it now lists against the code. They are correct:
  - `book`: patient (`AppointmentService.kt:106`), then slots in id order (`:108`, `:159`), then equipment in id order (`:191-194`).
  - `reassign`: appointment (`:255`), patient (`:258`), then slots (`:259`).
  - `cancel`: appointment (`:216`), then slot UPDATE (`:224`).
  - `closeRange`: slots `ORDER BY id FOR UPDATE`, then the appointment `FOR UPDATE` (`ScheduleService.kt:210`, `:217`). Note it lives in `ScheduleService.kt`, not a file called `SlotService`; `HolidayEquipmentService.kt:53` calls it as `slots.closeRange`.
- **New push test.** "a push is sent at once when there is no transaction" (`ReviewFixesTest.kt:309-315`) covers the branch of `NotificationInbox.afterCommit` that runs when no transaction is active (`NotificationInbox` file, lines 56-63). `IntegrationTestBase` is not `@Transactional`, so the test really runs without a transaction.
- **Test isolation fix.** "accepting an expired offer is refused" now cancels its overdue OFFERED row (`ReviewFixesTest.kt:93-94`), so tests that count expiries across the whole database are no longer affected.
- **Schema.** The migrations have not changed since commit `f2ec22a` (phase 1); `git log -- src/main/resources/db/migration` shows only that commit.
- **No regressions found** in the changed files.

### Missing or different
| requirement | status | evidence | suggested fix |
|---|---|---|---|
| ADR-052 must describe every cross-path deadlock | Partial | `docs/decisions.md` ADR-052 names only `cancel` vs `closeRange`. `reassign` also takes appointment then slot (`AppointmentService.kt:255`, `:259`) while `closeRange` takes slot then appointment (`ScheduleService.kt:210`, `:217`), so reassign/assign vs a holiday can deadlock too. The 409 mapping covers it, but the ADR leaves it out. | Add "`reassign` vs `closeRange`" to the deadlock sentence in ADR-052. |
| The 55P03 mapping should be reachable | Partial | `grep lock_timeout src/main` finds nothing, so PostgreSQL's default `lock_timeout = 0` makes statements wait forever. In production only 40P01 can happen, and ADR-052 suggests lock timeouts can happen too. | Either set a small `lock_timeout` (for example in the Hikari `connection-init-sql` or per booking transaction), or say in ADR-052 that the 55P03 mapping is defensive only. |
| ADR-037, ADR-039, ADR-041 product sign-off | Open product decision, not a defect | `docs/decisions.md:131`, `:137`, `:143-146`, `:197` | Product owner to sign off. |

### Security findings
| severity | issue | evidence | fix |
|---|---|---|---|
| Low | A lock timeout can't happen in production, so a holiday close-out that waits behind a long transaction holds request threads indefinitely instead of failing fast with 409. This is about availability, not data. | No `lock_timeout` setting under `src/main` | Set a bounded `lock_timeout` for the app's connections (see table above). |
| Info | `handleUncategorizedSql` passes other SQL errors to `handleUnexpected`, which logs the whole exception including the SQL text. Values are bind parameters, so none appear in the message, and the client gets only `internal`. Same behaviour as before. | `GlobalExceptionHandler.kt:49`, `:103` | None needed. |

No new endpoints, role handling, token storage or visibility rules changed in this commit.

### Test gaps
- **Lock-timeout test skips HTTP.** "a real lock timeout is answered as 409 concurrent-update" calls `handler.handleUncategorizedSql(thrown)` directly (`ReviewFixesTest.kt:298`). It proves the method's logic and that Spring leaves 55P03 uncategorised, but not that a real request through MockMvc picks this handler. It probably does, since Spring picks the most specific exception type. It also doesn't check the `detail` text in English and Arabic or the problem+json content type.
- **Non-retryable SQL errors.** No test covers an `UncategorizedSQLException` with another SQLSTATE returning 500 `internal` with no SQL text in the body.
- **Deadlock path.** No test covers 40P01, which Spring translates to a `PessimisticLockingFailureException` subclass, going through `handleLockFailure` to 409. `grep` for `CannotAcquireLock|DeadlockLoser|PessimisticLocking` in `src/test` finds nothing.
- **FOR NO KEY UPDATE.** No test shows that a notification or event insert for a patient goes through while that patient's row is locked by a booking. The change is right by PostgreSQL's lock rules, but a test would catch a regression back to `FOR UPDATE`.

### Could not verify
- **Docker build claim.** I could not check the README's timings or that `clinic-app` comes up healthy: building the image and running `docker compose up` would touch containers, which I was told not to do.
- **JdbcClient exception type.** The test shows `UncategorizedSQLException` for 55P03 only through `fx.jdbc` (a JdbcTemplate). I assume the production `JdbcClient` uses the same default exception translator, but I didn't confirm it at runtime.
- **ADR-037, ADR-039, ADR-041** are still waiting on product sign-off (open, not defects).

### Fix list for the implementer
1. In `docs/decisions.md` ADR-052, add that `reassign` (appointment, then slot) vs `closeRange` (slot, then appointment) can also deadlock and is answered with 409.
2. Either set a bounded `lock_timeout` for application connections (for example through Hikari `connection-init-sql`), or state in ADR-052 that the 55P03 mapping is defensive and can't fire while `lock_timeout` is 0.
3. Add a MockMvc-level test where a mocked or spied service throws `UncategorizedSQLException` with SQLSTATE 55P03, and check 409, `code=concurrent-update`, and the English and Arabic `detail`.
4. Add a test where an `UncategorizedSQLException` with another SQLSTATE (for example `XX000`) returns 500 `internal` and the body contains no SQL text.
5. Add a test where a `PessimisticLockingFailureException` (for example `CannotAcquireLockException`) thrown from a controller path returns 409 `concurrent-update`.
6. Add a test that, while one transaction holds the patient row with `FOR NO KEY UPDATE`, an insert into `notifications` for that patient succeeds inside a short `lock_timeout`.
7. Get product-owner sign-off on ADR-037, ADR-039 and ADR-041 and record it in `docs/decisions.md` (open product decisions, not defects).
