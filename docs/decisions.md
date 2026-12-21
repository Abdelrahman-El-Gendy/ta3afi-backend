# Architecture Decision Records

One line of reason per decision (core rules, section 0).

## ADR-001: Kotlin + Spring Boot 4.2, Gradle Kotlin DSL, JDK 21
Latest stable Spring Boot and Kotlin at project start; JDK 21 is the current LTS the setup guide installs.

## ADR-002: Package by feature under `com.ta3afi`
Matches the rules: each feature (`auth`, `booking`, ...) owns its controller, service, repository and DTOs; shared code lives in `common`.

## ADR-003: Flyway owns the schema, Hibernate only validates
`ddl-auto: validate`; V1 to V5 are copied unchanged from the design folder and are never edited once applied (changes go to V6+).

## ADR-004: Spring-managed UUIDs and Spring Data JPA auditing for audit fields
`@GeneratedValue(UUID)` plus `@CreatedDate/@LastModifiedDate/@CreatedBy`: the officially supported mechanism. The DB trigger still maintains `updated_at` for sync.

## ADR-005: JWT resource server with HS256 (shared secret) for now
Spring Security's OAuth2 Resource Server with `NimbusJwtDecoder`; one service both issues and verifies tokens, so a symmetric key from `JWT_SECRET` is enough. Move to RS256/JWKS if tokens are ever verified by another service.

## ADR-006: CSRF disabled
The API is stateless: no session, no cookies, the bearer token travels in the `Authorization` header, so browsers never attach credentials automatically and CSRF does not apply (Spring Security reference, "When to use CSRF protection").

## ADR-007: Actuator exposes only `health`
`management.endpoints.web.exposure.include=health`, details hidden, and the filter chain denies every other `/actuator/**` path.

## ADR-008: Problem Details through one `@RestControllerAdvice`
`ResponseEntityExceptionHandler` (Spring's recommended base) gives RFC 7807 for MVC errors; a `ProblemFactory` builds the localized body and is also used by the security entry point and access-denied handler, which run before MVC.

## ADR-009: BCrypt for passwords
Allowed by the rules and needs no extra dependency (Argon2 in Spring Security requires BouncyCastle).

## ADR-010: Redis fixed-window counters for rate limiting
Simple; increment and expiry run in one Lua script, so a crash can never leave a counter without a TTL, and a key that lost its TTL is repaired on the next hit (phase 01 review). Keys `rl:{endpoint}:{ip|account}` as in the database design. Upgrade to a sliding window only if needed.

## ADR-011: Locale from `Accept-Language`, Arabic default
`AcceptHeaderLocaleResolver` with `ar` and `en`; message bundles are UTF-8 (`messages.properties` is English, `messages_ar.properties` Arabic).

## ADR-012: First manager seeded by an opt-in startup runner
`SEED_ENABLED=true` plus env credentials; skips if a manager exists. No password hash is kept in the repo. Inserts through JDBC because the `User` entity belongs to Phase 2.

## ADR-013: Audit and execution-time concerns as AOP aspects
`@Audited` writes to `audit_log` in the caller's transaction; `ExecutionTimeAspect` times every `@Service` method; `SensitiveAccess` writes `sensitive_access_log` for Phase 3+ services.

## ADR-014: Notification providers behind interfaces
`EmailSender` (SMTP, MailHog locally) and `PushSender` (logging fake until FCM) so providers can be swapped.

## Phase 2

## ADR-015: Keyed hashing (HMAC-SHA256, `HASH_KEY`) for everything stored for verification
OTPs, invitation codes, refresh tokens and QR tokens are never stored in plain text. OTPs and invitation codes are short, so a plain hash could be brute-forced offline from a leaked table; the server-side key prevents that.

## ADR-016: Refresh tokens are opaque, rotated on every use, with family reuse detection
Each refresh swaps the token; presenting an already-used one revokes the whole family (`family_id`), as the schema intends. Access tokens stay 15 minutes, but every service call and permission check re-reads the account (ADR-030), so a suspended or removed user is refused at once and cannot renew a session.

## ADR-017: OTP in Redis, 8 characters, 10 minutes, 5 attempts
Alphanumeric without look-alike characters (no 0/O, 1/I/L). After 5 wrong guesses the code is destroyed and a new one must be requested. OTPs need no cleanup job because Redis expires them.

## ADR-018: Staff verify only after approval; patients verify right after signup
Patients: PENDING, then VERIFIED by OTP. Staff: PENDING, APPROVED by a manager (which emails the OTP link), then VERIFIED. Only VERIFIED accounts can log in.

## ADR-019: Permissions are checked in the database on every call, not stored in the token
`Ta3afiPermissionEvaluator` reads `user_permissions`, so a revoke is effective immediately. Managers hold every permission implicitly.

## ADR-020: QR tokens are issued on demand, not at signup
They are stored hashed and live 10 minutes, so a token created at signup could never be shown later. `POST /me/qr` issues (and revokes the previous) token whenever the app needs one; every user can do this once logged in.

**Status: needs product sign-off.** The phase file says every user gets a QR identifier at signup; this ADR deviates from that (review finding 19). Until the product owner decides, the on-demand behaviour stays.

## ADR-021: Promotion keeps profile rows
Promoting a doctor or assistant to manager only changes the role; their staff profile and history stay (no data is deleted). Only a VERIFIED doctor or assistant can be promoted (never a patient), their assistant links are closed and their individual permission grants are revoked (a manager holds every permission anyway).

**This bends design rule 1** (`staff_profiles` only for doctors and assistants): a manager who used to be staff keeps a `staff_profiles` row as history. It needs product sign-off (review finding 8).

## ADR-022: Soft delete frees the email
The unique email index ignores rows with `deleted_at`, so a removed user's address can sign up again; the old row keeps its history.

## ADR-023: Client IP is the peer address
`X-Forwarded-For` is not trusted by the rate limiter itself. Behind a reverse proxy, `server.forward-headers-strategy: native` (set in `application-staging.yml` and `application-prod.yml`) makes Tomcat resolve it from trusted (private-range) hops, so `remoteAddr` is the real client. `local` has no proxy and keeps the default.

## Phase 01 review follow-ups

## ADR-024: `application-local.yml` holds no connection defaults
Even local URLs, users and passwords come from environment variables (`.env`), so there is one way to configure every profile and no credential ever lives in a committed file. Source `.env` before `./gradlew bootRun` (see README).

## ADR-025: Audit advice runs inside the business transaction
`TransactionOrderConfig` gives the transaction advice a higher priority than `AuditAspect` (`LOWEST_PRECEDENCE`), so the audit row commits or rolls back with the change. A test proves it fails if the order is reversed.

## ADR-026: Staging does not publish API docs; placeholder secrets stop the app
Swagger/api-docs are off on `staging` and `prod`, on only for `local`. `StartupGuard` refuses to start outside `local` if `JWT_SECRET` (and, from Phase 2, `HASH_KEY`) still contains `change-me` (the example values).

## ADR-027: Built-in MVC errors use the same problem builder
`GlobalExceptionHandler.handleExceptionInternal` routes 404, 405, 406, 415 and unreadable bodies through `ProblemFactory`, so every error has `code`, `timestamp` and an Arabic or English text.

## Open items from the Phase 01 review (not code)
- CI has never run: the repo has no remote yet. The workflow now triggers on every push and has `permissions: contents: read`; actions are still pinned to major tags, not commit SHAs.
- Staging and production deploy steps are placeholders until a host is chosen; the production approval gate is a GitHub environment setting.
- Add an `aud` claim and validator to access tokens (low).
- After seeding the first manager, remove `SEED_MANAGER_PASSWORD` from `.env` and set `SEED_ENABLED=false`.

## Phase 02 review follow-ups

## ADR-028: Patient signup never reveals whether an email exists
Signup answers 201 with the same body shape whether or not the email is registered (a random id and `PENDING` for an existing account). The real owner gets an "already registered" email instead. Password hashing runs on both paths so timing is the same. Only a lost race on the unique index can still answer 409.

## ADR-029: Failed logins are throttled per account and IP, never per account alone
There is no hard account lock any more (the `users.locked_until` and `failed_login_count` columns stay unused). Failures are counted in Redis per (account, client IP): after `maxFailedLogins` (5) in `lockMinutes` (15) from one address, that address gets 401 `invalid-credentials` for the account, even with the right password, and further attempts are not counted. Someone who only knows an email can therefore block only their own address, never the real user. A per-IP limit (30 logins per 15 minutes) and an account-wide ceiling of 200 failures per window (botnet scale) remain. A throttled answer is identical to a wrong password and the password is always hashed, so neither the response nor timing reveals accounts or throttling. Accepted risk: above the ceiling an account is blocked for everyone until the window ends.

## ADR-030: Live accounts only, checked against the database
`CurrentUserService.user()` requires a VERIFIED, not removed account, and `Ta3afiPermissionEvaluator` reads role and status from the database (not the token). A suspended or removed manager therefore loses access at once. Role checks that only use the token (`hasRole`) still pass until the token expires, but every service call resolves the live user first and answers 401.

## ADR-031: Approval never fails because of a stale doctor link
If the invited doctor got another assistant, was suspended or removed, the assistant is approved anyway. The approve response carries `assistantLink` (`LINKED`, the reason it was skipped, or null) so the manager can link manually.

## ADR-032: Expected failures of wrong codes look the same
Too many wrong OTP guesses destroy the code and answer 400 `invalid-otp`, identical to a wrong code or an unknown email, so verify cannot be used to discover accounts. Refresh and logout are rate limited per IP. One password rule (`PASSWORD_MIN = 12`) applies to signup, manager creation and the seed.

## ADR-033: Audit rows carry before/after facts
`AuditDetails.put(...)` inside an `@Audited` method fills `audit_log.details` (status and role changes, assistant link outcome, permission code). Only ids, roles, statuses and codes: never passwords, tokens or free text. `refresh_tokens.ip_address` is filled from the request.

## ADR-034: Device tokens and specialties endpoints
`POST/DELETE /api/v1/me/devices` registers and revokes push tokens (token in the body, not the URL). `GET /api/v1/specialties` is public and lists active specialties so doctor signup can send valid ids.

## ADR-035: Unpaginated lookup lists
`GET /permissions`, `GET /users/{id}/permissions`, `GET /me/permissions` and `GET /specialties` return plain lists: they are small, bounded lookup tables, not growing data. Anything that grows with usage (users, invitations, approvals) is paginated.

## Phase 3

## ADR-036: Double booking is stopped twice: a slot row lock and the partial unique index
Booking runs in one transaction that locks the slot row (`SELECT ... FOR UPDATE`), checks it is OPEN, inserts the appointment and sets the slot BOOKED; `uq_appointments_live_slot` is the backstop if the code were ever wrong. Concurrency tests prove one winner out of eight racers, and that the index alone refuses a second live row. Equipment rows are locked in id order for the same reason (the last device cannot be reserved twice).

## ADR-037: JDBC (`JdbcClient`) for booking and sessions, JPA stays for users and auth
These features are lock-, range- and `RETURNING`-heavy (row locks, `tstzrange` overlap, `ON CONFLICT`, exclusion constraints), which SQL states exactly; the schema is still the source of truth and entities are not needed for it. Every list is paginated through one helper with a server-fixed sort order (no client-controlled `ORDER BY`).

## ADR-038: Medical columns use AES-256-GCM with the row and column as authenticated data
`FieldCipher` encrypts health profiles and clinical notes (`*_enc`) with a random IV per value; the additional authenticated data binds a value to its row and column, so copied ciphertext does not decrypt. The key is `ENCRYPTION_KEY` (base64, 32 bytes), `encryption_key_version` is written on every row so a key ring can be added later. Losing the key loses the data: back it up like any production secret.

## ADR-039: Sensitive reads are logged by an AOP aspect, `@SensitiveRead`
Services that return medical data are annotated; `SensitiveReadAspect` writes `sensitive_access_log` after a successful read (core rule 4). A patient reading their own data is not logged (the log answers "which staff member looked"). The annotated methods are `@Transactional` but not read-only, because the log row is written in the same transaction.

## ADR-040: "Treating doctor" means a live or completed appointment with the patient
Design rule 9 is implemented by `TreatingDoctors` (cancelled, no-show and reassign-needed appointments do not count). Clinical notes are stricter still: only the doctor who wrote a session can read it, and history across doctors shows each doctor only their own notes.

## ADR-041: Visibility rules per role
Patient: own bookings (with the condition text they wrote), plans, metrics. Doctor: own appointments, the condition text only on the single read (logged), plans and notes of patients they treat. Manager: appointment summaries and payment status, session `manager_summary`, plan header plus adherence; session metrics and the full plan only when a complaint of that patient against that doctor exists (one scope for sessions and plans since the Phase 3 review). Assistant: the linked doctor's schedule only (who, when, devices); never medical content, and denied on every clinical endpoint.

**Needs product sign-off:** the phase file says "manager sees full details only when a complaint exists" while design rule 9 says clinical notes are for the treating doctor only. Implemented as: a complaint opens plan steps, instructions and session metrics to the manager, never the raw clinical notes.

## ADR-042: Slots are generated from schedules in the branch's timezone and are never deleted
Times are stored in UTC; the weekly pattern (`10:00`) is interpreted in `branches.timezone` (Africa/Cairo, DST-safe). A nightly job and every schedule save generate 28 days ahead with `INSERT ... ON CONFLICT DO NOTHING` (also covers the exclusion constraint), skipping holidays and approved leave. Removing a schedule closes its future OPEN slots (`SCHEDULE_CHANGE`); adding one reopens them. Booked slots are never touched automatically.

## ADR-043: A holiday closes the day immediately; booked appointments need a manager
OPEN slots close (`HOLIDAY`); a BOOKED slot closes too and its appointment moves to `REASSIGN_NEEDED` (design rule 6) with a notification to the patient. Arrived, in-progress or completed appointments are left alone. `SlotService.closeRange` is reusable for approved leave in Phase 4.

## ADR-044: The waiting list holds an offered slot instead of auto-booking
A cancelled slot is offered to the oldest matching request (doctor, or specialty plus date window); it stays OPEN but booking refuses it for others until `offer_expires_at` (30 minutes), and patients do not see it in slot lists. Accepting is a normal booking, so every check still applies. Declining or ignoring passes it to the next patient (job every minute under ShedLock). A declined or expired entry is removed, not re-queued.

## ADR-045: Reminder chain is three claimed `UPDATE ... RETURNING` stages
Reminder at `reminder_lead_hours` (24), second at `second_reminder_lead_hours` (6) with at least 60 minutes between, then UNCONFIRMED within 2 hours of the start, shown to every manager. Lead times come from `branch_settings` when a row exists (Phase 4 creates it), else the defaults. Each stage claims its rows in one statement, so a replica or a repeat run cannot send a reminder twice, on top of ShedLock. Only `BOOKED` appointments are claimed; a patient who confirmed is never touched.

## ADR-046: Doctor suggestions are a rule-based matcher behind `DoctorMatcher`
English and Arabic keyword lists map to specialties; matching doctors with free slots come first, otherwise doctors are ranked by earliest free slot (`matchedBy` says which). It never books and never stores the condition text. Phase 5 replaces the implementation, not the endpoint.

## ADR-047: QR arrival is open to any assistant of the branch
`POST /qr/arrival` (manager, assistant, or `PATIENT_CHECKIN`) resolves the token with the Phase 2 service and records `ARRIVED` with server time, idempotently. The assistant sees doctor, time and devices only. Unlike the schedule view (linked doctor only) the scan is not limited to the linked doctor, because the person at the desk checks in everyone.

## ADR-048: Adherence is completed over expected, per step, capped at 100 percent
`ceil(frequency_per_week * days elapsed / 7)` completions are expected for a frequency step; a dated step expects one once due; unscheduled steps expect nothing. Extra work on one step never hides a missed one. The daily job reminds patient and doctor at most once per 20 hours per plan when a dated step is overdue or adherence is under 50 percent after a week.
A completion dated before the plan's start date (in the branch timezone) is refused with `invalid-completion`, so backdating cannot inflate adherence.

## ADR-049: Referral approval can move the appointment in the same transaction
The manager picks (or confirms) the receiving doctor, who must be an active doctor of the branch with the requested specialty; with `appointmentId` and `slotId` the existing booking moves to that doctor's slot and the referral becomes COMPLETED, otherwise APPROVED. Referral reasons are non-clinical by design because managers read them.

## ADR-050: Equipment and booking actions by manager-like users return the manager view
A doctor or assistant granted `APPOINTMENT_ASSIGN` gets branch-wide assign, manager-booking and cancel rights and the manager-shaped response (no condition text), not the narrower view of their own role.

## Open items from Phase 3
- Assistant readiness marking (`appointment_readiness`) and doctor-to-assistant tasks (`assistant_tasks`) are in the schema but not in the phase scope, so no endpoints yet.
- Prices stay 0 until Phase 4 (payments); `payment_status` is already exposed to patient and manager.
- Push goes through the logging fake until FCM is added; in-app notifications are real.
- Slot generation looks at approved leave rows; closing existing slots when leave is approved belongs to Phase 4 (`SlotService.closeRange` is ready for it).

## Phase 3 review follow-ups

## ADR-051: A doctor can never assign a patient into their own slot
`APPOINTMENT_ASSIGN` is for moving patients between other doctors' slots. A booked appointment makes a doctor that patient's "treating doctor" (ADR-040), so manager-booking and assignment answer 403 when the caller is a doctor and the slot is theirs.

## ADR-052: Patient row lock (NO KEY UPDATE); lock failures answer 409
`book` and `reassign` lock the patient row with `FOR NO KEY UPDATE`, so one patient's simultaneous bookings serialise and the overlap check cannot be raced. That mode does not conflict with the key-share locks that foreign-key inserts (notifications, events) take on the same row.
Actual lock orders: `book` = patient, then slots in id order, then equipment in id order. `reassign` = appointment, patient, slots in id order. `cancel` = appointment, then slot. `closeRange` (holidays) = slots, then appointments. Because `cancel` and `reassign` take appointment then slot while `closeRange` takes slot then appointment, a deadlock between a cancel or reassignment and a holiday close-out is possible but rare; PostgreSQL aborts one side and a deadlock (`PessimisticLockingFailureException`, SQLSTATE 40P01) or a lock timeout (SQLSTATE 55P03, which Spring leaves as an `UncategorizedSQLException`, verified by a test) is mapped to 409 `concurrent-update` (nothing was saved, the client retries) instead of a 500. Application connections run `SET lock_timeout = '5s'` (Hikari `connection-init-sql`), so a statement stuck behind a long transaction fails fast with that 409 instead of holding a request thread; an end-to-end test proves it.

## ADR-053: Pushes leave only after commit; write responses never carry clinical notes
`NotificationInbox` registers the push for `afterCommit`, so a rollback sends nothing. Starting, saving or completing a session returns no notes: they come back only through the logged `GET /sessions/{id}`.

## ADR-054: Leaving the waiting list while holding an offer releases the slot
Cancelling an OFFERED entry offers the slot to the next waiting patient, as declining does.

## Still waiting for the product owner
ADR-037 (JDBC instead of JPA entities for booking and sessions; a schema-contract test now checks the columns), ADR-039 (patients' own reads are not logged) and ADR-041 (manager and complaint scope).
