# Phase 1: Foundation

Prerequisite: read `00-core-rules.md`. This is the first phase, nothing before it.

## Schema
Apply `V1__foundation.sql`. See `06-database-design.md`.

## Scope
- Project setup: Kotlin, Spring Boot, Gradle Kotlin DSL, feature-based package structure
- Docker Compose: app, Postgres, Redis, MailHog
- Spring profiles: `local`, `staging`, `prod`; secrets via environment variables only
- Flyway baseline migration
- `branch` entity (one branch now, every other entity references `branch_id`)
- Unified error handling: RFC 7807 Problem Details through one `@ControllerAdvice`
- OpenAPI (springdoc) with `/api/v1` versioning and pagination conventions
- Base Spring Security config: OAuth2 Resource Server (JWT), method security enabled, CORS configured, CSRF disabled with the reason documented, Actuator locked down (health only)
- Audit infrastructure: audit fields on a base entity, an AOP audit aspect, and an `audit_log` table (who, what, entity, when)
- Execution-time measurement aspect
- Rate limiting infrastructure (Redis-backed), reusable by later phases
- ShedLock setup with its table migration
- Notification abstraction: interfaces for push (FCM) and email, with local fake or MailHog implementations
- Localization setup (Arabic and English messages)
- First-manager seed: a one-time command or script that creates the first `MANAGER` bound to the branch
- CI: GitHub Actions that builds, runs tests, builds the Docker image; merge to main deploys to staging; production needs manual approval
- `docs/decisions.md` created with the first ADR entries

## Done when
- `docker compose up` starts everything and the health endpoint responds
- The seed creates a manager who can authenticate
- CI passes on an empty feature branch
- All Definition of Done items in `00-core-rules.md` are met
