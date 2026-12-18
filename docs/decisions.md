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
Simple, atomic (`INCR` + `EXPIRE`), keys `rl:{endpoint}:{ip|account}` as in the database design. Upgrade to a sliding window only if needed.

## ADR-011: Locale from `Accept-Language`, Arabic default
`AcceptHeaderLocaleResolver` with `ar` and `en`; message bundles are UTF-8 (`messages.properties` is English, `messages_ar.properties` Arabic).

## ADR-012: First manager seeded by an opt-in startup runner
`SEED_ENABLED=true` plus env credentials; skips if a manager exists. No password hash is kept in the repo. Inserts through JDBC because the `User` entity belongs to Phase 2.

## ADR-013: Audit and execution-time concerns as AOP aspects
`@Audited` writes to `audit_log` in the caller's transaction; `ExecutionTimeAspect` times every `@Service` method; `SensitiveAccess` writes `sensitive_access_log` for Phase 3+ services.

## ADR-014: Notification providers behind interfaces
`EmailSender` (SMTP, MailHog locally) and `PushSender` (logging fake until FCM) so providers can be swapped.
