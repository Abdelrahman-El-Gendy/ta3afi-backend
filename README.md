# Ta3afi API (تعافي)

Kotlin + Spring Boot 4 backend. See `docs/decisions.md` for design decisions.

## Run everything with Docker
```
cp .env.example .env   # change the passwords and JWT_SECRET
docker compose up -d --build
curl localhost:8080/actuator/health
```
If port 8080, 5432 or 6379 is already taken on your machine, set `APP_PORT`, `POSTGRES_PORT` or `REDIS_PORT` in `.env`.
MailHog inbox: http://localhost:8025 · Swagger UI (local/staging): http://localhost:8080/swagger-ui.html

## Seed the first manager (one time)
Set `SEED_ENABLED=true`, `SEED_BRANCH_NAME`, `SEED_MANAGER_EMAIL`, `SEED_MANAGER_PASSWORD` (min 12 chars) in `.env`,
start the app once, then set `SEED_ENABLED=false` and delete `SEED_MANAGER_PASSWORD` from `.env`. It does nothing if a manager already exists.

## Run from the IDE or Gradle
```
docker compose up -d postgres redis mailhog
set -a; source .env; set +a
./gradlew bootRun
```

## Tests
`./gradlew test` (needs Docker: Testcontainers starts PostgreSQL 16 and Redis 7).

With Colima (no Docker Desktop), point Testcontainers at its socket first:
```
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
export TESTCONTAINERS_RYUK_DISABLED=true
```

## Auth in brief (Phase 2)
Public: `/api/v1/auth/{signup/patient,signup/staff,verify-otp,resend-otp,login,refresh,logout}`.
Managers: invitations, approvals, user management, permissions under `/api/v1/...` (see Swagger UI).
Local env needs `HASH_KEY` (32+ chars) next to `JWT_SECRET`.
