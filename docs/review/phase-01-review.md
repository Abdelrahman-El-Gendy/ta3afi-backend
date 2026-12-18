### Verdict
APPROVE WITH FIXES
The Phase 01 foundation is in place and works. Migrations V1..V5 are byte-identical to the design folder, security defaults are sound, the 15 Phase 01 tests pass, and the running compose stack reports health UP.
The gaps are small: OpenAPI documents pagination wrongly, the rate limiter is not atomic, the seeded manager is never shown to authenticate with a password, CI was never run, and several infrastructure pieces (execution-time, ShedLock, notifications, sensitive-access, OpenAPI) have no tests.

### Done correctly
- **Fixed schema.** `cmp` shows that V1..V5 in `src/main/resources/db/migration/` are byte-identical to `Backend-Setting up/V*.sql`. `ddl-auto: validate` is set (`application.yml:13`). Test `all five migrations apply and Hibernate validates the Branch entity` checks that there are 5 successful Flyway rows and that Branch saves and loads.
- **Branch entity matches the V1 `branches` columns.** `Branch.kt:14-26` plus `BaseEntity.kt:20-43` cover `char(3)` currency, `deleted_at`, `created_by`, `created_at` and `updated_at`.
- **Project setup.** Kotlin, Boot 4.2.1, Gradle KTS, JDK 21 toolchain, group `com.ta3afi` (`build.gradle.kts:1-22`). Packages are by feature (`branch`, `common/*`, `seed`).
- **Docker Compose.** It defines app, postgres:16, redis:7 (password set) and mailhog, with healthchecks. Required secrets use `:?` and have no defaults (f2ec22a `docker-compose.yml:1-77`). I checked the running stack with read-only commands: all 4 containers are healthy. `/actuator/health` gives 200 `{"status":"UP"}` on the mapped port 18080. `/actuator/env` and `/actuator/info` give 401, and `/api/v1/branches` without a token gives 401.
- **Profiles.** local, staging and prod profile files exist. Datasource, Redis, JWT and seed secrets come only from env variables, with no defaults (`application.yml:7-9,23,61,69-72`). Prod turns springdoc off (`application-prod.yml`).
- **Security baseline (`SecurityConfig.kt` at f2ec22a):**
  - Resource server with a JWT HS256 decoder that checks the issuer and requires a secret of at least 32 bytes (lines 85-91).
  - `@EnableMethodSecurity` (line 37).
  - CSRF disabled, with the reason given in a comment and in ADR-006 (lines 47-49).
  - Stateless sessions.
  - Actuator: health is permitted and every other `/actuator/**` path is `denyAll` (lines 53-55). `show-details: never` (`application.yml:51`).
  - CORS uses an allow-list from env and `allowCredentials=false` (lines 101-110).
  - The 401 and 403 responses are Problem Details (lines 112-120).
- **RFC 7807.** There is one `@RestControllerAdvice` (`GlobalExceptionHandler.kt:22`, the only advice in `src/main`). The catch-all hides internals (lines 65-70), and `server.error.include-stacktrace: never` is set.
- **Localization.** ar and en bundles, Arabic by default, chosen by Accept-Language (`WebConfig.kt:16-27`, `messages*.properties`). Test `unknown branch in token gives a localized 404` asserts both languages.
- **Role tests for the Phase 01 endpoints.** `listing branches is MANAGER only` covers all 4 roles. `current branch is readable by every authenticated role` and `missing or bad token gives a 401 problem+json` cover the no-token and bad-token cases. Both controller methods have `@PreAuthorize` (`BranchController.kt:22,28`).
- **Pagination.** `PageResponse` exists and the page size is capped at 100 (`application.yml:26-27`). Test `page size is capped at 100` covers it.
- **Audit:**
  - `BaseEntity` carries the audit fields, filled by JPA auditing (`AuditingConfig.kt`).
  - The `@Audited` aspect writes `audit_log` (`AuditAspect.kt`, `AuditLogWriter.kt`). Test `audited method writes an audit_log row` covers it.
  - The DB trigger makes the log append-only. Test `audit log is append-only` covers DELETE.
- **First-manager seed (`ManagerSeed.kt`):**
  - It is opt-in with `SEED_ENABLED`.
  - It checks that a password of at least 12 characters is given (line 36).
  - It skips when a manager already exists (lines 40-44).
  - It stores a BCrypt hash, never logs the password, and writes an audit row (line 57). The repo holds no hash or SQL seed, which meets 06 rule 13 and the 07 note.
  - Test `seed creates one verified manager bound to the branch, with a hashed password` covers it.
- **ShedLock.** `@EnableSchedulerLock` with a JDBC provider using DB time (`SchedulingConfig.kt`), and the table comes from V1.
- **Notifications.** `EmailSender` (SMTP to MailHog) and `PushSender` (a logging fake that never logs the token or body) sit behind interfaces (`Notifications.kt`).
- **Dockerfile.** Multi-stage build, runs as a non-root user (`Dockerfile:10-13`).
- **`docs/decisions.md`.** It holds ADR-001..014, and `.env` is in `.gitignore`.

**Test run.** I ran `./gradlew test --rerun` with the given DOCKER_HOST and Testcontainers socket settings. Result: BUILD SUCCESSFUL, 34 tests, 0 failures, 0 errors. The Phase 01 tests all passed (15/15):
- FoundationIntegrationTest: 11/11
- RateLimiterTest: 2/2 (unit, MockK)
- ManagerSeedIntegrationTest: 2/2

The other 19 tests are Phase 02 and out of scope.

### Missing or different
| requirement | status | evidence | suggested fix |
|---|---|---|---|
| OpenAPI with pagination conventions (01 scope) | Different | The live `/v3/api-docs` shows `/api/v1/branches` with one required query param `pageable` of schema `Pageable`, not `page`/`size`/`sort` (`BranchController.kt:24`). | Annotate the parameter with `@ParameterObject` (springdoc) so `page`, `size` and `sort` are documented and optional. |
| "The seed creates a manager who can authenticate" (01 Done when) | Partial | At f2ec22a there is no login endpoint. Test `a token for the seeded manager reaches manager-only endpoints` mints a JWT with `TestTokens` and never checks the password, so only the hash match is shown (`ManagerSeedIntegrationTest.kt:38`). | Once Phase 02 login exists, add a test that logs in with the seeded email and password and gets a token. |
| "CI passes on an empty feature branch" (01 Done when) | Partial | `ci.yml:3-6` runs on `push` to `main` and on `pull_request` only. A push to a feature branch without a PR does not run CI, and CI has never run because there is no remote. | Add `push: branches: ['**']`, or state that a PR is required, then push and attach a green run. |
| Merge to main deploys to staging; production needs manual approval (01 scope, 00 §1) | Partial | Both deploy jobs are `echo` placeholders (`ci.yml:32-33,43-44`). The manual gate depends on GitHub environment protection rules that are not in the repo. | Record this as an open item or ADR. Configure required reviewers on the `production` environment and replace the placeholders when the host is chosen. |
| 07-local-setup step 7: `application-local.yml` sets datasource, Redis and mail | Different | `application-local.yml` only sets log levels. The DB URL has no default (`application.yml:7`), so running from the IDE needs the `.env` to be sourced (README). There is no ADR for this. | Add an ADR line explaining why (secrets only via env), or add non-secret local defaults (URL, host, port) to `application-local.yml`. |
| Problem Details for built-in MVC errors via `ProblemFactory` (ADR-008) | Partial | `ResponseEntityExceptionHandler` defaults (404 NoResource, 405, 415, unreadable JSON) are not passed through `ProblemFactory`. They lack the `code` and `timestamp` properties and are not localized from the bundles. Only `handleMethodArgumentNotValid` is overridden (`GlobalExceptionHandler.kt:52-63`). | Override `handleExceptionInternal` to rebuild the body with `ProblemFactory`. |
| Sensitive-data access logging as AOP (00 §4) | Different (acceptable) | `SensitiveAccess.kt` is a component that services must call by hand. It is not an aspect, and ADR-013 records this. | Accept for now. Phase 3 must call it on every medical read. |
| Soft delete honored for branches | Partial | `BranchService.list` uses `findAll(pageable)`, which returns soft-deleted branches (`BranchService.kt:16`). | Filter on `deletedAt IS NULL`. |

### Security findings
| severity | issue | evidence | fix |
|---|---|---|---|
| Medium | The rate limiter is not atomic. If the app dies or Redis fails between `INCR` and `EXPIRE`, the key never expires, which permanently locks out that IP or account. ADR-010 calls it "atomic", which is wrong. | `RateLimiter.kt:19-20`, `docs/decisions.md` ADR-010 | Use a Lua script (INCR + EXPIRE NX in one call) or `SET key 0 EX window NX` then `INCR`. Correct the ADR wording. |
| Low | `.env.example` has a JWT secret placeholder of at least 32 bytes, so an unchanged copy boots with a publicly known signing key. Nothing guards against this in staging or prod. | f2ec22a `.env.example:16`; `SecurityConfig.kt:87` checks length only | Refuse to start when the secret equals the example value, or when not on the `local` profile with a placeholder. |
| Low | Swagger UI and api-docs are `permitAll` in every profile, so they are public on staging (prod turns them off). | `SecurityConfig.kt:54`, `application-staging.yml` | Turn springdoc off on staging too, or require auth there. Record the decision as an ADR. |
| Low | The audit and sensitive-log IP is `request.remoteAddr` with no forwarded-header handling, so behind a proxy it records the proxy IP. | `AuditAspect.kt:32`, `SensitiveAccess.kt:17` | Set `server.forward-headers-strategy=framework` (with a trusted proxy) when deploying. Note: Phase 02 added `common/web/ClientIp.kt`; check it covers the aspects. |
| Low | The claim that the audit row commits or rolls back with the business change is not guaranteed. The `@Audited` advice and `@Transactional` have no defined order, so the audit insert may run outside the transaction. | `AuditAspect.kt:15-18,19-21` (no `@Order`) | Give the aspect an `@Order` that runs inside the transaction advisor, and test rollback. |
| Low | The JWT decoder checks only the default validators plus the issuer. There is no audience check. | `SecurityConfig.kt:89` | Add an `aud` claim and validator when tokens are issued (Phase 02). |
| Low | The CI workflow has no `permissions:` block, and actions are pinned to major tags. | `ci.yml` | Add `permissions: contents: read` and pin actions to SHAs. |

I found no secrets, hashes or default passwords committed outside the local example config. The seed logs only the user id (`ManagerSeed.kt:58`).

### Test gaps
- **Execution-time aspect:** there is no test at all (`ExecutionTimeAspect.kt`).
- **ShedLock:** nothing checks that the lock provider works or that `@Scheduled` jobs need `@SchedulerLock`. That is acceptable while there are no jobs, but it is unverified.
- **Notifications:** neither `SmtpEmailSender` nor `LoggingPushSender` is exercised. No test checks delivery to MailHog or a GreenMail stand-in.
- **SensitiveAccess and `sensitive_access_log`:** there is no write test and no append-only test.
- **Append-only:** only DELETE on `audit_log` is tested. UPDATE is not (`FoundationIntegrationTest.kt:44-48`).
- **OpenAPI:** no test fetches `/v3/api-docs` or checks its paths, so the DoD item "OpenAPI docs updated" is unverified by tests. The pagination problem above shows the cost.
- **JWT negatives:** only a malformed token is tested. Expired tokens, wrong issuer, wrong signature and `alg=none` are not.
- **Error format:** the 500 catch-all (no stack trace), 405, unreadable JSON and validation-error bodies are not tested.
- **Seed:**
  - Not tested: skipping when a manager exists, rejecting a password under 12 characters, and actually logging in.
  - At f2ec22a the seed test shared the DB with other tests and did not assert that the branch came from `SEED_BRANCH_NAME`; its own comment admitted it might reuse any branch. Phase 02 later rewrote the test to use its own Postgres container and assert "Seeded Branch". So the Phase 01 claim was weaker than it looked.
- **Duplicate coverage:** `rate limiter blocks after the limit…` repeats the unit test, and neither covers the missing-TTL failure mode.
- **Brittle check:** `all five migrations apply…` asserts exactly 5 Flyway rows, so it breaks as soon as V6 is added.

### Could not verify
- **CI passes.** The repo has no remote, so the workflow has never run.
- **Staging and prod deploy plus the manual approval gate.** The steps are placeholders, and the gate lives in GitHub environment settings outside the repo.
- **That the exact f2ec22a tree passes 15 tests.** I ran the suite on the working tree, where `IntegrationTestBase.kt` and `ManagerSeedIntegrationTest.kt` were later changed by Phase 02. I did not check out f2ec22a, because the read-only rule bars creating a worktree or extracted copy.
- **That `docker compose up` works from the Phase 01 state.** The running `clinic-app` container (healthy, health UP on host port 18080) was built from the current tree, which includes Phase 02 code. I did not rebuild or restart containers.
- **Port 8080 on the host belongs to another process (`node`, PID 84804)**, so the README's `curl localhost:8080/actuator/health` would hit the wrong server on this machine. The app runs with `APP_PORT=18080`.

### Phase 01 files later changed by Phase 02 (for the record, not findings)
- `SecurityConfig.kt` adds `/api/v1/auth/**` permitAll.
- `AppProperties.kt` adds `auth` and a required `hashKey`.
- `application.yml` adds `ta3afi.hash-key: ${HASH_KEY}`.
- `docker-compose.yml` and `.env.example` add `HASH_KEY`.
- `messages.properties` and `messages_ar.properties` each gain 53 lines.
- `IntegrationTestBase.kt` imports `TestBeans`, exposes redis, and adds the hash-key property.
- `ManagerSeedIntegrationTest.kt` now uses its own Postgres container and asserts the branch name.
- `README.md` and `docs/decisions.md` were extended.

### ADRs
- **ADR-001..004, 006, 007, 009, 011, 014:** I agree. None of them bends a product decision.
- **ADR-005 (HS256):** I agree for a single service. The move to RS256 is noted.
- **ADR-008:** I agree with the approach, but it is only half applied (built-in MVC errors bypass `ProblemFactory`).
- **ADR-010:** I agree with fixed-window counting, but the "atomic" claim is false (see the Medium finding).
- **ADR-012:** I agree. An opt-in ApplicationRunner meets the "one-time command" rule, and the "skip if a manager exists" behaviour is sound. Operators must remove `SEED_MANAGER_PASSWORD` from `.env` afterwards, and the README should say so.
- **ADR-013:** I agree. Sensitive-access logging being a manual call rather than an aspect slightly bends 00 §4 ("AOP usage"). That is acceptable if Phase 3 enforces the call on every medical read.

### Fix list for the implementer
1. Make `RateLimiter.tryAcquire` atomic: one Lua script doing INCR and setting EXPIRE when the key has no TTL. Add a test where the key exists without a TTL. Fix the ADR-010 wording.
2. Add `@ParameterObject` to the `Pageable` parameter in `BranchController.list`. Add an integration test that fetches `/v3/api-docs` and asserts `page`, `size` and `sort` are present on `/api/v1/branches`.
3. Override `handleExceptionInternal` in `GlobalExceptionHandler` so all built-in MVC errors go through `ProblemFactory` (with `code`, `timestamp` and localized text). Add tests for 405, unreadable JSON and the 500 catch-all (no stack trace).
4. Give `AuditAspect` an explicit `@Order` that runs inside the transaction. Add a test that a rolled-back `@Transactional @Audited` method leaves no audit row.
5. Change the CI trigger so feature-branch pushes run CI. Add `permissions: contents: read`. Push to a remote and record one green run.
6. Filter soft-deleted branches in `BranchService.list`.
7. Add tests for the seed: it is skipped when a manager exists and it fails on a short password. In Phase 02, add a test that the seeded manager logs in with their password.
8. Add tests for an expired token, wrong issuer and wrong signature on `/api/v1/branches/current`.
9. Add tests for UPDATE on `audit_log`, plus write and append-only checks for `sensitive_access_log` via `SensitiveAccess.record`.
10. Add a test for `EmailSender` (GreenMail, or a MailHog container) and a small test for `ExecutionTimeAspect`.
11. Refuse to start in staging and prod with the `.env.example` JWT secret. Turn springdoc off, or require auth for it, on staging, and record that as an ADR.
12. Record an ADR for why `application-local.yml` holds no connection defaults. Change the README to mention `APP_PORT` when port 8080 is taken.
13. Change the migration-count assertion to ">= 5", or to "V1..V5 present and successful", so V6 does not break it.
