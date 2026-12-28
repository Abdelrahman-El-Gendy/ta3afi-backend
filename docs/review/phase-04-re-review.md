Phase 04 re-review. All paths are under `/Users/abdelrahmanelgendy/AndroidStudioProjects/KMP/Ta3afi/Ta3afi-Backend/Ta3afi-Backend-App`. `K/` = `src/main/kotlin/com/ta3afi/`, `T/` = `src/test/kotlin/com/ta3afi/`.

I ran the test suite. The new findings below come from reading the code. I did not reproduce them with tests, because I am read-only.

### Verdict
**APPROVE WITH FIXES**
13 of the 15 fix items are done. Items 3 and 5 are partial. My own `./gradlew build --rerun-tasks` passed: 201 tests, 0 failures, 0 errors, 0 skipped, which matches the implementer's count.
Fix three money bugs before merge: refunding a second charge marks a paid session unpaid, money paid after a cancellation can be reported as "refund due" but then be missing from the list, and a refund can itself be refunded.

### Status of the previous fix list

| # | Item | Status | Evidence |
|---|---|---|---|
| 1 | Server decides what is a deposit | Fixed, tested | `K/payments/PaymentService.kt:171-175`; the flag is gone from `PaymentModels.kt:15-22`. All three policies are tested (`T/payments/PaymentReviewFixesTest.kt:43,56`). |
| 2 | Cancel from `REASSIGN_NEEDED` is refundable | Fixed, tested | `K/payments/RefundPolicy.kt:11`; test `:68`. A related case is still open (new finding 4). |
| 3 | Overpayment | Partial | Open checkouts are limited (`PaymentService.kt:79-83`), managers are notified (`PaymentLedger.kt:47-49`), and excess can be refunded (`:112`); tests `:80,90,107`. Gaps: refund of a refund, and refunds-due does not show the amount owed (findings 3 and 5). |
| 4 | Paymob timeouts and client test | Fixed, tested | `K/payments/Paymob.kt:35-40`; `T/payments/PaymobGatewayTest.kt:43,52,58` |
| 5 | Reprocess failed events, alert managers | Partial | Works on redelivery (`WebhookService.kt:32-52`; tests `:118,133`). Problems: refunding a second charge is booked wrongly, and the endpoint answers 200 to events it could not apply (findings 1 and 6). |
| 6 | Auth and capture | Fixed, tested | `WebhookService.kt:62-63`; test `:148` |
| 7 | Check-in after the shift | Fixed, tested | `K/attendance/AttendanceService.kt:98`; `T/attendance/AttendanceFlowTest.kt:141` |
| 8 | Leave approved after a late arrival | Fixed, tested | `K/leave/LeaveService.kt:105-111`; `AttendanceFlowTest.kt:150` |
| 9 | `amountPaid` and `amountDue` | Fixed, tested | `K/booking/AppointmentService.kt:372-374`; test `:202`. Small issue in finding 8. |
| 10 | Manual location consent | Fixed as you decided | ADR-059 and the OpenAPI text (`K/attendance/AttendanceWeb.kt:48`) |
| 11 | Reused cash key | Fixed, tested | `PaymentService.kt:56-62`; test `:186` |
| 12 | Latitude and longitude together | Fixed, tested | `K/settings/SettingsService.kt:50`; test `:217` |
| 13 | Zone flags and methods for the manager | Fixed, weakly tested | `AttendanceService.kt:54-55,266-267`; `AttendanceFlowTest.kt:163` |
| 14 | Remaining test gaps | Fixed | Holiday, cap and waive: `AttendanceFlowTest.kt:173,185`. Pending, void, part refund, currency, unknown order: `PaymentReviewFixesTest.kt:118,133,160`. Audit before/after: `:217`. |
| 15 | Leave reason, webhook 401 body, `*.swp` | Fixed, tested | `LeaveService.kt:38` and `T/leave/LeaveFlowTest.kt:96`; `PaymentControllers.kt:79` and test `:229`; `.gitignore:10` matches the swap file |
| 16 | Product sign-off | Open | ADR-057's text is corrected. ADR-057 and ADR-058 still say they need sign-off. The dates in ADR-060 also need a decision. |

### Done correctly
- **Schema:** the `V1..V5` migrations are unchanged and there is no new one.
- **Webhook trust:** the signature check still fails closed and compares in constant time (`Paymob.kt:90-98`). A `SUCCEEDED` payment is never downgraded (`WebhookService.kt:71-74`).
- **Repeat alerts:** redelivering an event with the same error does not alert again (`WebhookService.kt:43`).
- **Locks:** the gateway call runs outside any transaction (`PaymentService.kt:86-91`), and `open-in-view` is false.
- **Penalties:** leave approval waives only `PROPOSED` penalties and never changes a confirmed one (`LeaveService.kt:108`).
- **Messages:** the English and Arabic files have the same keys.
- **Secrets:** I found no secrets, tokens or coordinates in the new log lines. The new warning logs only the order id and an error code.

### Missing or different

| # | Requirement | Status | Evidence | Suggested fix |
|---|---|---|---|---|
| 1 | `amount_paid` reflects the money held (rule 3) | Different | A second charge on an order is not booked (`WebhookService.kt:71-74`). When the manager refunds it at the gateway, the refund callback finds the first payment by order id and is booked against it (`:55,69,89-99`). The patient paid once, but the session becomes `UNPAID`. | Book the second charge as its own payment row (transaction id, no order id), so it shows as excess and its refund nets out. |
| 2 | Refund after cancellation | Partial | A checkout opened before a cancellation can still be paid afterwards. The webhook always sends `REFUND_DUE` (`WebhookService.kt:83-85`). The payment is still a `DEPOSIT`, so under `NEVER`, or a late cancel under `BEFORE_CUTOFF`, it is treated as forfeited (`RefundPolicy.kt:9-15`) and missing from refunds-due. | Treat a payment with `paid_at` after `cancelled_at` as always refundable. |
| 3 | Refunds match real payments | Different (new bug) | `refund()` never checks that the target is not itself a `REFUND`. The new excess rule (`PaymentService.kt:112`) allows it while excess remains. Example: payments of 60 and 240, price cut to 100. Refund the 60 (60 paid out), then refund that refund (60 more). If the session is then cancelled with a full refund, the 240 is paid back too: 360 out against 300 in. `GREATEST(..., 0)` hides it (`PaymentLedger.kt:43`). Manager only. | Reject targets of kind `REFUND` or not `SUCCEEDED`. |
| 4 | Center-caused disruption is refundable | Partial, product decision | After leave, if the manager moves the patient to a new slot, the status returns to `BOOKED` (`AppointmentService.kt:278`). If the patient then cancels that slot, only a cancel directly from `REASSIGN_NEEDED` counts (`RefundPolicy.kt:11`), so the deposit can be forfeited. ADR-057 does not mention this. | Also accept an earlier `REASSIGNED` event, or record the choice in ADR-057. |
| 5 | Refunds-due shows what is owed | Partial | With excess, every unrefunded payment is listed at its full amount (`PaymentService.kt:123`, `PaymentModels.kt:28-42`). Two payments of 300 on a 300 session list 600, but 300 is owed. The endpoint summary still says "on cancelled appointments" (`PaymentControllers.kt:56`). | Add a refundable amount to the response and update the summary. |
| 6 | Unapplied payments can be settled | Partial | Unapplied events get HTTP 200 (`PaymentControllers.kt:80-81`), so automatic redelivery is unlikely. A callback arriving before the order id is saved (`PaymentService.kt:92`) stays `unknown-order`. Managers are alerted, but no endpoint lets them apply it. | Return a non-2xx for `unknown-order`, or reprocess stored events once the order id is saved. |
| 7 | Retry an online payment | Partial | A patient who loses the checkout page is blocked for up to 30 minutes, with or without the same key, and cannot get the URL back (`PaymentService.kt:77,83`). | Product decision: let the patient abandon the open checkout, or accept the wait. |
| 8 | Amount due for assistants | Partial | `amountDue` ignores status (`AppointmentService.kt:374`), so a cancelled session shows money due that cannot be collected. An unpriced session shows 0. | Omit it for `CANCELLED` and `NO_SHOW`, and when the price is 0. |

**ADR opinions**
- **ADR-055, 056, 058:** unchanged from my last review.
- **ADR-057:** now honest and matches your decision. It should also cover findings 2 and 4.
- **ADR-059:** agree. It records your consent decision, the end-of-shift rule and the limit on confirmed penalties.
- **ADR-060:** agree, but the dates still need owner acceptance.
- **ADR-061:** agree.
- **ADR-062:** agree with the intent. "Retried on redelivery" is weaker than it sounds, because the 200 answer gives the gateway no reason to redeliver.

### Security findings

| Severity | Issue | Evidence | Fix |
|---|---|---|---|
| Medium | Refunding a second charge marks a paid session unpaid (finding 1). | `WebhookService.kt:55,71-74,89-99` | Book the second charge separately. |
| Medium | Money received after a cancellation can be left out of refunds-due (finding 2). | `RefundPolicy.kt:9-15`, `WebhookService.kt:83-85` | Compare `paid_at` with `cancelled_at`. |
| Medium | A refund row can be refunded, allowing more cash out than came in (finding 3). | `PaymentService.kt:99-117` | Validate kind and status. |
| Low | A real payment can stay unapplied, with only an alert (finding 6). | `PaymentControllers.kt:80-81` | See finding 6. |

The earlier High finding, the client-controlled deposit flag, is closed. I found no new authorization, anonymity or secret-handling problem.

### Test gaps
- **Findings 1 to 4:** no test covers any of them. `PaymentReviewFixesTest.kt:133` stops after the second-charge alert and never sends the refund.
- **Online charge on top of cash (`:107`):** checks the total and the notification, but not refunds-due or the refund.
- **Center disruption (`:68`):** sets `REASSIGN_NEEDED` by SQL instead of approving a leave.
- **Zone fields (`AttendanceFlowTest.kt:163`):** checks only that `checkInWithinZone` exists, with no zone set, so its value is null. The check-out fields are not checked.
- **Leave and lateness:** nothing checks that a `CONFIRMED` penalty survives a later leave approval.
- **Geofence:** only a latitude without a longitude is tested, not the reverse.
- **Still open from last time:** the attendance job's ShedLock lock is untested, and the role matrix still accepts any of seven statuses for allowed roles.

### Could not verify
- **Paymob against a real account:** checkout URL, order id matching, refund and void callback shapes, the signature field order, and how Paymob retries after a 200 or an error.
- **"Clean build run twice":** I can confirm only my own run.
- **Docker image and Compose start:** not run, because it is outside my allowed commands.
- **CI:** the work is uncommitted, so there is no CI run.

### Fix list for the implementer
1. Book a second successful charge on an order as its own payment, so refunding it does not mark the session unpaid. Test the charge, second charge and refund sequence.
2. Make any payment received after the cancellation refundable whatever the policy, with a test under `NEVER`.
3. In `refund()`, reject a target that is a `REFUND` or not `SUCCEEDED`, with a test while excess is still open.
4. Decide whether a patient moved after a center disruption keeps the right to a refund. Implement it or record it in ADR-057. (Product decision first.)
5. Add the refundable amount to refunds-due and correct the endpoint summary.
6. Make `unknown-order` events recoverable: answer non-2xx, or reprocess them once the order id is saved.
7. Hide `amountDue` for cancelled, no-show and unpriced sessions.
8. Decide whether a patient can abandon an open checkout before the 30 minutes end. (Product decision.)
9. Strengthen the tests listed above: zone values and check-out fields, confirmed penalty after leave, and disruption through a real leave approval.
10. Get product sign-off on ADR-057, ADR-058 and the dates in ADR-060.
11. Before committing, decide whether the untracked `.claude/skills/` folder belongs in this PR. It is not Phase 4 work.
