Phase 04 review. Paths are relative to `/Users/abdelrahmanelgendy/AndroidStudioProjects/KMP/Ta3afi/Ta3afi-Backend/Ta3afi-Backend-App`. `K/` = `src/main/kotlin/com/ta3afi/`, `T/` = `src/test/kotlin/com/ta3afi/`.

The behavioural findings come from reading the code; I did not reproduce them with new tests, because I am read-only.

### Verdict
**APPROVE WITH FIXES**
The core "Done when" items hold: only the signed webhook marks an online payment paid, leave never becomes absence, and doctors read complaints only through the anonymous view. My own full `./gradlew build --rerun-tasks` passed: 177 tests, 0 failures, 0 errors, 0 skipped.
Fix the money-rule gaps before merge: a patient can bypass the deposit refund policy, a patient can lose a deposit after the center caused the disruption, and overpayments have no refund path.

### Done correctly
- **Schema:** V1..V5 are unchanged since commit 0138fe3 (`git diff 0138fe3 -- src/main/resources/db` is empty). There is no new migration.
- **Webhook authentication:** HMAC-SHA512 with a constant-time compare, failing closed when no secret is set (`K/payments/Paymob.kt:80-95`). Unsigned, wrong and tampered calls get 401 with no effect (`T/payments/PaymentFlowTest.kt:100`).
- **Webhook handling:** events are idempotent, a SUCCEEDED payment is never downgraded, amount and currency are checked, and only signed non-card fields are stored (`K/payments/WebhookService.kt:26-65`; `PaymentFlowTest.kt:121,134`).
- **Rule 3 (recompute in the same transaction, under the appointment lock):** `K/payments/PaymentLedger.kt:21-41`. The cash race is tested (`T/payments/Phase4SecurityMatrixTest.kt:93`).
- **Rule 6 (leave approval):** slots close, appointments go to `REASSIGN_NEEDED`, and the patient and manager are notified (`K/leave/LeaveService.kt:87-107`; `T/leave/LeaveFlowTest.kt:29,84`).
- **Leave visibility and decisions:** only the manager decides, and the linked doctor can only read (`LeaveFlowTest.kt:67`). A decline needs a reason, which reaches the requester (`:44`).
- **Rules 7 and 8 (complaints):** own completed appointment only, one rating per appointment. The doctor query touches only `complaints_for_doctor` and returns dates without times (`K/complaints/ComplaintService.kt:63-104`; `T/complaints/ComplaintFlowTest.kt:24,37,56`).
- **Rule 11 (attendance):** server time, grace period, own rate then branch default, penalty only PROPOSED, `ON_LEAVE` instead of `ABSENT` (`K/attendance/AttendanceService.kt:85-168,178-215`; `T/attendance/AttendanceFlowTest.kt`).
- **Location privacy:** coordinates are not stored; only the inside-zone flag is.
- **Compensation:** manager only, and the figures are kept out of the audit log (`K/attendance/PayrollService.kt:47-63`).
- **Authorization:** every Phase 4 endpoint except the webhook has `@PreAuthorize`. The matrix covers 32 endpoints with 4 roles and with no token (`Phase4SecurityMatrixTest.kt:64,69`).
- **Settings:** changes are audited with before and after values (`K/settings/SettingsService.kt:47-65`). The Phase 3 reminder job reads the lead times (`K/booking/ReminderService.kt:40,46`).
- **Job:** the sweep uses `@SchedulerLock` (`K/attendance/AttendanceWeb.kt:98-99`).
- **Secrets:** Paymob keys come from environment variables only, with empty defaults. I found none hardcoded.

### Missing or different

| Requirement | Status | Evidence | Suggested fix |
|---|---|---|---|
| Deposit refund follows the manager setting | Partial | The patient sends the `deposit` flag (`K/payments/PaymentModels.kt:20-24`). Omitting it stores PARTIAL (`PaymentService.kt:154-158`), which is always refundable (`RefundPolicy.kt:10`), even under `NEVER`. | Decide on the server, for example treat any payment made before the session as a deposit. Needs a product decision. |
| Center-caused cancellation is always refundable (ADR-057) | Different | After doctor leave, the appointment is `REASSIGN_NEEDED`. If the patient then cancels, `cancelled_by` is the patient, so the deposit policy applies and the deposit can be forfeited (`BookingSupport.kt:20`, `AppointmentService.kt:219-232`, `RefundPolicy.kt:10-13`). | Treat a cancellation from `REASSIGN_NEEDED` as made by the center. The previous status is in `appointment_events`. |
| Amount paid stays consistent with price | Partial | The outstanding check counts only SUCCEEDED payments (`PaymentService.kt:148-152`), so two PENDING online payments, or one plus cash, can both succeed. `setPrice` can also go below what was paid (`:37-45`). Refunds require `CANCELLED` (`RefundPolicy.kt:9`), so the excess is not listed, not notified, and cannot be refunded in cash. | Refuse or reuse an open PENDING payment. List overpayment in refunds-due, notify managers, and allow refunding the excess. |
| Each session exposes price, amount paid and status | Partial | `AppointmentResponse` has `price` and `paymentStatus` but no `amountPaid` (`K/booking/AppointmentModels.kt:61-81`). Assistants get neither price nor status (`AppointmentService.kt`, `toResponse`), although they record cash. | Add `amountPaid` for patient and manager. Give the linked assistant the amount due. |
| Tracking only with consent and during shifts | Partial | Consent and shift window are checked only for `GEOFENCE`. With a zone set, `MANUAL_BUTTON` must send coordinates with no consent and at any hour (`AttendanceService.kt:133-145`). | Product decision: require consent for manual location, or record that pressing the button is consent. |
| Reliable absence record | Partial | After the job marks `ABSENT`, a manual check-in at any later time that day overwrites it with LATE (`AttendanceService.kt:104-111`; the only guard is `check_in_at IS NULL`). | Refuse check-in after shift end, or keep `ABSENT`. |
| Approved leave and lateness | Partial | Approval updates only `PENDING` and `ABSENT` rows (`LeaveService.kt:103`). If the doctor was already LATE that day, the row and the PROPOSED penalty remain. | On approval, void the proposed penalty for covered days or flag it to the manager. |
| Zone result usable by the manager | Partial | `check_in_within_zone`, `check_out_within_zone` and the methods are stored but missing from `AttendanceResponse` (`AttendanceService.kt:51-55`). | Add them to the manager view. |
| Leave request has dates and a reason | Different | `reason` is optional (`LeaveService.kt:38`). | Make it required, or record the choice. |
| Withdrawing approved leave | Missing (not explicitly required) | Only PENDING can be cancelled (`LeaveService.kt:79`). A mistaken approval cannot be undone through the API. | Product decision; if wanted, reopen slots with `reopenRange`. |

**ADR opinions**
- **ADR-055:** agree. One gap: an event with a processing error is never retried (see Security findings).
- **ADR-056:** agree for now. Refunds depend on an unverified callback shape.
- **ADR-057:** disagree as implemented. It does not disclose that the patient chooses the deposit flag, and its claim about cancellations by the center fails for `REASSIGN_NEEDED`. It also means a late-cancelled full prepayment is always refundable. Needs product sign-off.
- **ADR-058:** reasonable given the schema. Needs product sign-off, because no patient can pay until a manager prices the booking.
- **ADR-059:** mostly agree. It does not mention the missing consent check for manual location, or check-in after the shift.
- **ADR-060:** agree. A doctor who saw one patient that day can still infer who complained from the date, so the owner should accept that risk or remove the dates. The spec says "text only".

### Security findings

| Severity | Issue | Evidence | Fix |
|---|---|---|---|
| High | A client-controlled flag bypasses the manager's refund policy, against the "never trusted to the client" core rule. A manager still has to pay the refund out, but the API lists it as owed. | `PaymentModels.kt:23`, `PaymentService.kt:154-158`, `RefundPolicy.kt:10` | Decide the kind on the server. |
| Medium | The Paymob call uses a static `RestClient.create` with no configured timeout. A hanging gateway can hold request threads. | `Paymob.kt:48` | Set connect and read timeouts. |
| Medium | A signed event that ends in `unknown-order` or a mismatch is stored and answered 200. A replay is then ignored, so a real payment could be lost with no alert. | `WebhookService.kt:29-35,41` | Allow events with `processing_error` to be reprocessed, and notify managers or log a warning. |
| Medium | Every successful child transaction is treated as a refund. `is_capture` and `is_auth` are signed but dropped, so a capture could be booked as a refund and an authorisation as a payment. Matters only if auth/capture integrations are used. | `Paymob.kt:91-94`, `WebhookService.kt:50,67-79` | Carry both flags and ignore or reject those types. |
| Low | A second successful transaction on an already paid order is dropped with no error or notice. | `WebhookService.kt:52` | Record a processing error and notify managers. |
| Low | The cash idempotency lookup uses patient and key only. Reusing a key for another appointment or amount returns 201 with the old receipt and records nothing. | `PaymentService.kt:52,160-162` | Compare appointment, amount and method; return 409 on mismatch. |
| Low | Settings PUT resets omitted fields to defaults (documented in the README), and accepts a latitude without a longitude, which silently disables the zone. | `SettingsService.kt:18-29`, `AttendanceService.kt:141-142` | Require both coordinates or neither, and consider requiring all fields. |
| Low | The webhook's 401 has an empty body instead of RFC 7807. | `PaymentControllers.kt:78` | Return a Problem Details body. |
| Low | A Vim swap file is untracked in the test tree and not ignored. It could be committed, or an editor may still have the file open. | `T/support/.IntegrationTestBase.kt.swp` | Do not commit it; add `*.swp` to `.gitignore`. |

I found no secrets, tokens or coordinates written to logs by the new code.

### Test gaps
- **Refund policy:** only the default `BEFORE_CUTOFF` is exercised. `ALWAYS` and `NEVER` are never tested for effect; the settings test only stores `NEVER` (`PaymentFlowTest.kt:192`). Nothing tests a non-deposit payment, a cancellation by the center, or a cancel from `REASSIGN_NEEDED`.
- **Overpayment:** no test for two pending online payments, online plus cash, or a price lowered below the amount paid.
- **Webhook:** pending, voided, currency mismatch, unknown order, failed-then-succeeded and partial refunds are untested.
- **Paymob client:** `PaymobGateway.createOrder` has no test; `FakeGateway` replaces it (`T/support/TestBeans.kt`). The `refund-through-gateway` error is also untested.
- **Attendance:** the holiday branch, the `maxDailyDeduction` cap (the test reaches 45 with a cap of 50, `AttendanceFlowTest.kt:51,60`), a successful waive, and check-in after `ABSENT` are untested.
- **Lateness and leave:** covered only for leave approved in advance, inserted by SQL (`AttendanceFlowTest.kt:124`). Approving leave when an attendance row already exists is untested.
- **Settings audit:** the test counts rows but does not check the before and after values.
- **Job lock:** no test covers the ShedLock lock on the attendance job.
- **Security matrix:** allowed roles pass on any of 200, 201, 204, 400, 404, 409 or 503 with random ids, so it proves access control, not that the endpoint works.

### Could not verify
- Paymob against a real account: checkout URL, intention host, `intention_order_id` matching the callback's `order.id`, and the refund callback shape. The tests sign with the same field order as the code, so they cannot prove that order is Paymob's.
- "A fresh image started healthy": I did not build or run the image, because my allowed commands exclude it.
- That attendance tests were checked by mutations, and the order in which tests were written: nothing in the repo shows it.
- CI: the work is uncommitted, so there is no CI run for it.

### Fix list for the implementer
1. Decide on the server whether a payment is a deposit; do not trust the client's `deposit` flag. Add tests for `ALWAYS`, `NEVER` and `BEFORE_CUTOFF`. (Product decision first.)
2. Treat a patient cancelling a `REASSIGN_NEEDED` appointment as a cancellation by the center for refunds, with a test.
3. Prevent overpayment from parallel PENDING payments. Make any excess, including after a price cut, visible in refunds-due and refundable, with tests.
4. Add connect and read timeouts to the Paymob client, and test `createOrder` against a stub HTTP server.
5. Let webhook events with a `processing_error` be reprocessed, and alert managers on unknown order, mismatch or a second successful charge.
6. Carry `is_auth` and `is_capture` into `GatewayTransaction`, and never book a capture as a refund or an authorisation as a payment.
7. Refuse check-in after the shift ends, or keep the `ABSENT` status, with a test.
8. On leave approval, handle an existing LATE record and its PROPOSED penalty, with a test.
9. Expose `amountPaid` to patient and manager, and the amount due to the linked assistant.
10. Decide and record whether manual check-in location needs consent, then enforce it.
11. Reject a reused cash idempotency key when the appointment, amount or method differs.
12. Require geofence latitude and longitude together.
13. Show the within-zone flags and check-in/out methods to the manager.
14. Fill the remaining test gaps: holiday, daily cap, waive, webhook pending/voided/currency/unknown order, and audit before/after values.
15. Make the leave reason required or record why not; return Problem Details on the webhook 401; add `*.swp` to `.gitignore` and leave the swap file out of the commit.
16. Get product sign-off on ADR-057, ADR-058 and the dates in ADR-060, and correct ADR-057's text.
