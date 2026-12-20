# Phase 4: Payments, Attendance, Leave, Complaints

Prerequisite: read `00-core-rules.md`. Phases 1 to 3 must be complete and passing.

## Schema
Apply `V4__payments_attendance_leave_complaints.sql`. Doctors read complaints only through the `complaints_for_doctor` view. See `06-database-design.md` (service-layer rules 3, 7, 8, 11).

## Scope

### Payments
- Cash: recorded manually by an assistant or manager
- Online: through a payment gateway (Paymob first), with Apple Pay or QR code on the client side. Payment status changes only through the gateway's verified webhook, never from the client. Never store card data.
- Each session has a price, an amount paid, and a status (`UNPAID`, `PARTIAL`, `PAID`)
- Supported patterns: deposit, full prepayment, pay at session, pay after session
- Every payment is its own record (amount, method, received by, timestamp)
- Deposit refund on cancellation follows a manager setting
- Receipts and invoice history for patients
- Idempotent webhook handling

### Attendance
- Doctors check in and out; official time is always server time
- Geofence-assisted: the client reports entering or leaving the zone, plus a manual in-zone check-in button
- Tracking only during shifts and only with the user's consent
- Lateness counted in minutes after a configurable grace period
- The system records lateness and sends warnings automatically; any deduction is applied only after manager confirmation
- Approved leave days are never counted as absence
- Per-doctor salary or per-minute rate is sensitive and visible to the manager only

### Manager settings (per branch)
- Grace period, per-minute rate, deduction rules, deposit refund policy
- Every change is audit-logged (who, what, when)

### Leave
- Doctors and assistants request leave with dates and a reason
- The manager approves or declines; a decline requires a reason, sent to the requester as a notification
- An assistant's request is visible (read-only) to the linked doctor; the decision stays with the manager
- On approval: close the doctor's slots, flag conflicting appointments for the manager, move affected patients to a reassignment queue with notifications

### Complaints and ratings
- After each session the patient submits a rating and optionally a complaint
- The manager sees the patient's identity; the doctor sees the complaint text only, anonymously
- Status: `NEW`, `UNDER_REVIEW`, `RESOLVED`, with the manager's resolution notes logged

### Manager dashboard and reports
- Patients today, doctors present, cancellations, open complaints, revenue, reports
- Notification to the manager on last-minute cancellations

### Scheduled jobs (ShedLock)
- Late-attendance calculation and warning generation

## Done when
- A forged client-side "payment done" has no effect, proven by a test; only the verified webhook changes status
- Lateness and leave interaction is covered by tests
- Complaint anonymity for doctors is covered by security tests
- All Definition of Done items in `00-core-rules.md` are met
