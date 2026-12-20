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
