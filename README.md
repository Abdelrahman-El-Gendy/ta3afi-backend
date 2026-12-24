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

## Booking, scheduling and sessions in brief (Phase 3)
Local env also needs `ENCRYPTION_KEY` (base64 of 32 bytes: `openssl rand -base64 32`). It encrypts health profiles and clinical notes; back it up, because losing it makes that data unreadable.

- Scheduling: `/doctors/{id}/schedules`, `/doctors/{id}/slots`, `/holidays`, `/slots/{id}/close|reopen`, `/equipment`
- Booking: `GET /doctors`, `POST /booking/suggestions`, `POST /appointments` (send an `Idempotency-Key` UUID), `/appointments/{id}/confirm|cancel|assignment`, `/waiting-list`, `POST /qr/arrival`
- Sessions: `POST /appointments/{id}/session`, `/sessions/{id}`, `/plans`, `/plan-steps/{id}/completions`, `/patients/me/health-profile`, `/patients/{id}/metrics|history`, `/referrals`, `/doctors/me/stats`
- Jobs (ShedLock): appointment reminders every 15 minutes, waiting-list offer expiry every minute, slot generation nightly, adherence reminders daily at 08:00
All of it is listed with request and response shapes in Swagger UI (`/swagger-ui.html`, local profile).

## Payments, attendance, leave and complaints in brief (Phase 4)
- Payments: `PUT /appointments/{id}/price`, `/appointments/{id}/payments/cash|online`, `/payments`, `/payments/refunds-due`, `/payments/{id}/refund`, gateway callback `POST /payments/webhooks/paymob`
- Attendance: `/attendance/consent|check-in|check-out|me`, `/attendance`, `/penalties`, `/staff/{userId}/compensation`
- Leave: `/leave-requests` and `/{id}/approve|decline|cancel`. Appointments to reassign: `GET /appointments?status=REASSIGN_NEEDED`
- Complaints: `/appointments/{id}/feedback`, `/complaints`
- Money rules: anything paid before the session is a deposit; `PAYMENT_PROBLEM` and `REFUND_DUE` notifications need a manager to look
- Manager: `/settings` (PUT replaces all fields), `/dashboard`, `/reports?from=&to=`
- Job (ShedLock): late attendance every 5 minutes

Online payment needs the `PAYMOB_*` variables (see `.env.example`); set the dashboard's processed callback to `https://<host>/api/v1/payments/webhooks/paymob`.
It has **not** been run against a Paymob account: check the checkout URL, a real callback (including a refund) in test mode before going live.

### Docker build memory

`docker compose up -d --build` compiles the app inside Docker. The Dockerfile compiles Kotlin in-process with a 1 GB Gradle heap, so it builds in a 1.9 GB Colima VM (verified on a 1.9 GiB Colima VM: `docker compose up -d --build app` finished with `clinic-app` healthy in about 2.5 minutes with cached dependency layers, about 4 minutes from scratch; no ERROR in the log). Give the VM more memory (`colima start --memory 4`) for faster builds.
