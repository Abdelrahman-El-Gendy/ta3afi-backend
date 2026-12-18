# Phase 2: Auth, Invitations, Approvals

Prerequisite: read `00-core-rules.md`. Phase 1 must be complete and passing.

## Schema
Apply `V2__auth_users_invitations.sql`. OTPs live in Redis, not in Postgres. See `06-database-design.md` (service-layer rules 1, 2, 13).

## Scope

### Patient
- Open signup with name, email, password, and other profile data
- Email verification by OTP: alphanumeric (mixed letters and numbers), short expiry, limited attempts, stored hashed
- Login after verification; patients do not need manager approval

### Doctor and Assistant (one shared flow, differing only by role)
- Signup requires a valid invitation code created by a manager
- Invitation: one-time, expiring, stored hashed, bound to email, role, and branch. A signup with a mismatched email is rejected. The manager can revoke unused invitations.
- Doctor fields: first name, last name, email, password, seniority, shift start and end, join date, expected promotion date, one or more specialties
- Password is set at signup. The OTP is not a password.
- Account states: `PENDING`, `APPROVED`, `VERIFIED`, or `DECLINED`
- The manager receives a push notification for each pending request and approves or declines
- On approval, the user receives an email link containing an OTP to confirm the email and joining; after verification they enter the app
- Assistant is linked to a doctor through a separate link table (one assistant per doctor now, enforced in the service layer so it can be relaxed later). The manager sets the link when creating the invitation; the doctor may optionally choose their assistant.

### Manager management
- Promote existing users or add managers, bound to a branch
- Suspend or remove staff (soft delete, historical data stays)
- Grantable permissions: `permissions` and `user_permissions` tables, custom `PermissionEvaluator`, endpoints for the manager to grant and revoke

### QR identifier
- Every user gets a QR identifier at signup: a long random ID containing no personal data, short-lived and renewable. The backend resolves it and checks the scanner's permission.

### Scheduled jobs (ShedLock)
- Expire OTPs and invitation codes
- Clean up expired refresh tokens

## Security notes
- Rate limit login, signup, OTP, and invitation endpoints per IP and per account
- Role-based security tests for every endpoint added here, including the rule that signup can never select `MANAGER`

## Done when
- Full flows work end to end in tests: patient signup and OTP, doctor invite, signup, approval, and verification, assistant linking
- All Definition of Done items in `00-core-rules.md` are met
