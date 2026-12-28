Phase 04, second re-review. All paths are under `/Users/abdelrahmanelgendy/AndroidStudioProjects/KMP/Ta3afi/Ta3afi-Backend/Ta3afi-Backend-App`. `K/` = `src/main/kotlin/com/ta3afi/`, `T/` = `src/test/kotlin/com/ta3afi/`.

The new findings come from reading the code. I did not reproduce them with tests, because I am read-only.

### Verdict
**APPROVE WITH FIXES**
Eight of the nine items are fixed and tested. Item 8 is partial: it works for full payments, but a deposit checkout that is replaced and then paid twice is not shown as owed. The three money bugs from the last review are closed.
My own `./gradlew build --rerun-tasks` passed: 210 tests, 0 failures, 0 errors, 0 skipped. I found no High issue. Fix finding 1 before merge; the rest are Low.

About the test run: my first `./gradlew test` failed 191 of 210 tests because Testcontainers could not find Docker. This machine uses Colima, and I had not set the variables from `README.md:28-32`. With them set, everything passed, so this was not a code failure.

### Status of items 1–9

| # | Item | Status | Tested? | Evidence |
|---|---|---|---|---|
| 1 | Second charge gets its own payment | Fixed | Yes | `K/payments/WebhookService.kt:92-95,114-126`; refund attribution `:132-148`; test `T/payments/PaymentReviewFixesTest.kt:245` covers charge, second charge, redelivery and both refunds |
| 2 | Money received after a cancellation is refundable | Fixed | Yes, under `NEVER` | `K/payments/RefundPolicy.kt:10` (`paid_at > cancelled_at`); tests `:263,274`. The second test proves the forfeited deposit stays forfeited. |
| 3 | A refund or unfinished payment cannot be refunded | Fixed | Yes, with excess still open | `K/payments/PaymentService.kt:105`; test `:287` |
| 4 | A patient moved after a center disruption keeps the refund right | Fixed as the owner decided | Yes, through a real leave approval | `RefundPolicy.kt:12`; the event is written at `K/booking/ScheduleService.kt:222`; test `:305`; ADR-057 |
| 5 | Refundable amount in refunds-due | Fixed | Yes | `PaymentService.kt:119-129`, `PaymentModels.kt:43`; summary corrected at `PaymentControllers.kt:56`; tests `:85,245,274,287` |
| 6 | `unknown-order` is recoverable | Fixed, with a narrow race left (finding 2) | Yes, main path | 409 at `PaymentControllers.kt:81`; replay at `WebhookService.kt:33-45` and `PaymentService.kt:92`; tests `:126,325` |
| 7 | Hide `amountDue` when it means nothing | Fixed | Yes | `K/booking/AppointmentService.kt:374`; test `:343` |
| 8 | A new checkout replaces the unfinished one | Partial | Full payments only | `PaymentService.kt:81-82`; test `:85`. Part payments are finding 1. |
| 9 | Stronger tests | Fixed | n/a | Zone values and check-out fields `T/attendance/AttendanceFlowTest.kt:196`; confirmed penalty `:213`; real leave approval `PaymentReviewFixesTest.kt:305` |

### Done correctly
- **Locking:** cash, refunds, price changes, cancellation and webhook booking all lock the appointment row. Two charges or refunds on one session cannot be computed at the same time.
- **Time comparison:** `cancelled_at` and the webhook's `paid_at` both use `clock_timestamp()` under that lock (`AppointmentService.kt:223`, `WebhookService.kt:101`), so their order is reliable.
- **No double booking:** the unique event id, the unique transaction id and `ON CONFLICT DO NOTHING` (`WebhookService.kt:120`) prevent it.
- **Refundable amounts:** the excess left after policy refunds is shared newest payment first (`RefundPolicy.kt:24-34`). I worked through cancelled, forfeited, late-payment and price-cut combinations by hand. The listed total never exceeded what is owed. The refund endpoint also caps each refund at the open excess (`PaymentService.kt:107`).
- **Superseded checkouts:** if the old one is still paid, the webhook books it. The gateway call still runs outside any transaction.
- **Schema:** `V1..V5` are unmodified and there is no new migration.
- **Messages:** the English and Arabic files have the same keys.

### Missing or different

| # | Requirement | Status | Evidence | Suggested fix |
|---|---|---|---|---|
| 1 | Item 8: if both checkouts are paid, the extra is shown as excess | Partial | "Extra" means only money above the price. Example: price 300, a deposit checkout of 100 is replaced by another of 100, and both are paid. The session holds 200, so there is no excess, no alert (`PaymentLedger.kt:47`) and no refunds-due row. Both rows are `DEPOSIT`, so a late cancel or `NEVER` forfeits both. ADR-057 says the extra "is owed back". | When a `CANCELLED` (superseded) payment succeeds after its replacement was paid, or the reverse, alert the managers and make the duplicate refundable. If the owner wants it kept as credit towards the price, say so in ADR-057. |
| 2 | Early callbacks are always applied | Partial | A callback can look up the order just before `PaymentService.kt:91` saves it, then commit its event just after the replay at `:92` has read the list. The replay runs once, so recovery depends on Paymob retrying after the 409. The same is true if the replay fails (`WebhookService.kt:41-43`). | Add a small job that replays `unknown-order` events whose order now exists. |
| 3 | Every gateway refund is booked | Partial | A refund must fit in one charge (`WebhookService.kt:137`). Several part refunds across two charges can leave enough in total but not in one row. The refund then becomes `refund-mismatch`, gets a 200, and `amount_paid` stays too high. Rare, and managers are alerted. | Split the refund across charges, or record the leftover. |
| 4 | Payments received before a cancellation follow the policy | Different, needs a decision | `paid_at` is when the webhook was processed. If the patient pays, cancels, and the webhook arrives later, the deposit counts as paid after the cancellation and is refundable even under `NEVER`. ADR-057 says "arrives after", so this may be intended. | Confirm the choice in ADR-057. |
| 5 | Clear alerts for managers | Partial | A second charge is now booked, but the log says "not applied" (`WebhookService.kt:69,125`) and the notification says it "could not be applied" (`messages.properties:259`). `REFUND_DUE` says "A cancelled appointment" even for excess on a live session (`:201`). | Reword both messages in both languages. |

**ADR opinions**
- **ADR-057:** agree with both owner decisions. The sentence about two paid checkouts is not true for part payments (finding 1).
- **ADR-062:** agree. It should mention the `order#transaction` value stored in `gateway_order_id` (`WebhookService.kt:122`). It should also say that recovery relies partly on gateway retries.
- **ADR-055, 056, 058 to 061:** no change from my last review.

### Security findings

| Severity | Issue | Evidence | Fix |
|---|---|---|---|
| Medium | A patient can pay a deposit twice through replaced checkouts, with no alert, and forfeit both on cancelling (finding 1). | `PaymentService.kt:82`, `PaymentLedger.kt:47`, `RefundPolicy.kt:10` | See finding 1. |
| Low | With the open-checkout limit gone, a patient can start unlimited checkouts. Each one makes a gateway call with a read timeout of up to 10 s, and there is no rate limit on this endpoint. The core rules do not require one here. | `PaymentService.kt:72-93`; `RateLimiter` is used only in auth, QR and invitations | Add a per-patient limit. |
| Low | An early callback can be missed by the replay (finding 2). | `PaymentService.kt:91-92` | Scheduled replay. |
| Low | A valid part refund can be left unbooked (finding 3). | `WebhookService.kt:137-140` | Split it across charges. |

I found no new authorization, anonymity or secret-handling problem. The new log line contains only the order id and an exception class name.

### Test gaps
- **Superseded checkouts:** only the full-price case is tested, not deposits. Two checkouts started at the same time are not tested.
- **Replay:** the test finishes the callback before the order id is saved, so the race in finding 2 is not covered. Neither is a replay that fails or ends in a mismatch.
- **Refund attribution:** no test with part refunds across two charges.
- **Second charge:** not tested on a cancelled session, or with two deliveries at the same time.
- **Weak old test:** `AttendanceFlowTest.kt:163` still checks only that the zone field exists. The new test at `:196` covers the real values.
- **Not in items 1–9, still open:** longitude without latitude, the attendance job's ShedLock lock, and the role matrix that accepts any of seven statuses. I did not re-check the last two in this pass.

### Could not verify
- **Paymob against a real account:** whether it retries after a 409, the shape of refund and void callbacks, whether a replaced checkout stays payable, and whether one order can really be charged twice.
- **The race in finding 2:** found by reading, not reproduced.
- **CI:** the work is uncommitted, so there is no CI run.
- **Docker image build and Compose start:** not run, because it is outside my allowed commands.

### Fix list for the implementer
1. Handle two paid checkouts whose total is not above the price: alert the managers and make the duplicate refundable, with a deposit test under `NEVER`. Ask the owner first if it should count as credit instead.
2. Add a scheduled replay (ShedLock) for `unknown-order` events whose order id now exists.
3. Let one gateway refund be split across several charges on the order, with a part-refund test.
4. Add a per-patient rate limit to starting an online payment.
5. Correct the second-charge log line and the `payment-problem` and `refund-due` texts, in English and Arabic.
6. Record in ADR-057 whether a payment made before a cancellation but reported after it is refundable. (Product decision.)

**Still open from the previous list**
- **Item 10:** product sign-off on ADR-057, ADR-058 and the dates in ADR-060. The headings of ADR-057 and ADR-058 still say "needs product sign-off". The owner's two new decisions are written into ADR-057, but the rest of it is not signed off.
- **Item 11:** `.claude/skills/` is still untracked (it contains `test-driven-development`). Decide whether it belongs in this PR before committing.
