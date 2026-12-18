# Core Rules: Physiotherapy Center Backend

Read this file first. It applies to every phase. Each phase file (01 to 05) adds its own scope on top of these rules.

## Product name
The app is called **Ta3afi** (Arabic: **تعافي**, meaning "recovery"). It is built for one physiotherapy center now and will become a multi-center SaaS later.
- Use `ta3afi` in lowercase for technical names: Gradle group `com.ta3afi`, application ID and bundle ID `com.ta3afi.app`, base package `com.ta3afi`, Docker image `ta3afi-api`, OpenAPI title "Ta3afi API".
- Never hardcode a center's name in code or strings. A center (branch, later tenant) supplies its own display name and logo; the platform name is Ta3afi.
- Multi-center (SaaS) readiness: `branch_id` is already on every entity. When SaaS arrives, add a tenant level above branches with a new migration; do not redesign now.
- The local database name `clinic` and container names are development placeholders and can stay.

## 0. Role and Working Rules
You are a senior Spring Boot engineer. Build the backend for a physiotherapy center app. Kotlin Multiplatform clients on Android and iOS consume it.
- Follow the officially recommended Spring and Spring Security approaches. No invented or custom security schemes.
- When a decision has several valid options, pick the officially recommended one and write a one-line reason in `docs/decisions.md` (ADR file).
- Work phase by phase. Do not start a phase before the previous one compiles, passes tests, and runs via Docker Compose.
- Every phase ends with: migrations, tests, OpenAPI docs, and a short summary of what was built.

## 1. Tech Stack
- Kotlin + Spring Boot (latest stable), Gradle Kotlin DSL
- PostgreSQL + Flyway (every schema change is a migration file; `ddl-auto` is `validate` only)
- Redis: only for OTP and short-lived codes, and rate limiting
- Spring Security with the OAuth2 Resource Server (JWT); short-lived access token plus rotating refresh token
- Passwords: Argon2 or BCrypt
- Spring Data JPA, Bean Validation, springdoc-openapi
- Spring AOP for cross-cutting concerns; `@Scheduled` plus ShedLock for cron jobs
- Testing: JUnit 5, MockK, Testcontainers (real Postgres and Redis)
- Local environment: Docker Compose (app, Postgres, Redis, MailHog for email)
- CI: GitHub Actions: build, test, build Docker image; merge to main deploys to staging; production deploy requires manual approval
- Notifications: Firebase Cloud Messaging (push) and Resend or SendGrid (email), behind an interface so providers are swappable
- Zero cost during development: everything runs locally. Free tiers only for staging.

## 2. Architecture Rules
- Layered: controller, service, repository. Controllers contain no business logic.
- Separate DTOs from entities. Map explicitly.
- Package by feature (`auth`, `users`, `invites`, `booking`, `sessions`, `payments`, `attendance`, `leave`, `complaints`, `chat`, `ai`), each with its own layers.
- API: REST, versioned under `/api/v1`, pagination on all lists, one unified error format (RFC 7807 Problem Details) through a single `@ControllerAdvice`.
- Every entity carries `branch_id` from day one (one branch now, multi-branch later).
- Soft delete for users with `deleted_at`. Historical sessions and records are never lost.
- Audit fields on entities: `created_at`, `updated_at`, `created_by`.
- Secrets only via environment variables and Spring profiles (`local`, `staging`, `prod`). Nothing hardcoded.
- Lock down Spring Actuator (only health exposed publicly), configure CORS properly, and disable CSRF only because the API is stateless and token-based (document this in the ADR).

## 3. Security Requirements
- Roles: `MANAGER`, `DOCTOR`, `ASSISTANT`, `PATIENT`.
- Enforce permissions in the backend using method security (`@PreAuthorize`) on every endpoint. The apps only display what the server allows.
- Granular grantable permissions: a manager can grant extra permissions to specific users (for example, an assistant allowed to manage equipment). Model as `permissions` plus `user_permissions`, checked through a custom `PermissionEvaluator`.
- Public signup is allowed only for `PATIENT`. Doctor and assistant signup requires a valid invitation code. The `MANAGER` role can never be self-selected. The first manager is created by a one-time seed script or command; later managers are created or promoted by an existing manager and bound to a branch.
- Rate limiting on login, signup, OTP, and invitation endpoints, per IP and per account.
- Anything stored for verification (OTP, invitation code) is hashed, never plain text.
- Security tests are mandatory: each role is tested against each endpoint it must and must not access.
- The app will be public on Google Play, so all protection is enforced on the backend, never trusted to the client.

## 4. AOP Usage (not scattered across services)
- Audit log: who did what to which entity and when (approvals, settings changes, permission grants)
- Custom permission checks where annotations are not enough
- Execution-time measurement on service methods
- Sensitive-data access logging: every read of a patient's medical data is recorded

## 5. Scheduled Jobs Rule
All `@Scheduled` jobs use ShedLock so they never run twice when the server is replicated. Each phase file lists the jobs it introduces.

## 6. Cross-cutting
- Languages: error and notification messages are localized (Arabic and English). Store UTC and return ISO-8601.
- Data protection: encryption for sensitive fields, account and data deletion on request, activity log, daily automatic backups. Design with Egypt's personal data protection law and GDPR in mind.
- Offline-first support: the sync API supports incremental sync (`updated_since`), idempotency keys for writes, and conflict handling. Booking, payments, and approvals are server-confirmed only.

## 7. Database (fixed design)
The database schema is already designed. Do not invent or change tables on your own.
- Source of truth: the Flyway files `V1__foundation.sql` to `V5__chat_ai.sql`. Copy them unchanged into `src/main/resources/db/migration/`.
- Explanation, relationships, and the rules the service layer must enforce: `06-database-design.md`. Read it before each phase.
- JPA entities must match the schema (`ddl-auto: validate`). If an entity needs something the schema lacks, add a new migration (`V6__...`) and record the reason in `docs/decisions.md`. Never edit an applied migration.
- Local environment: see `07-local-setup.md` (PostgreSQL 16, Redis, MailHog via Docker Compose).

## 8. Definition of Done (each phase)
- Migrations apply cleanly on an empty database
- Unit tests plus Testcontainers integration tests pass in CI
- Role-based security tests pass
- OpenAPI docs updated
- `docker compose up` runs the whole system locally
