# Local Setup (zero cost)

Short answer to "SQL Server or what?": **PostgreSQL**, running in Docker. It is free, it is what the migrations are written for, and it is the same engine you will use on staging and production. Do not install SQL Server; the SQL files use PostgreSQL features (exclusion constraints, partial indexes) that SQL Server does not have.

## What you install once
1. **Docker Desktop** (runs Postgres, Redis, and MailHog).
2. **JDK 21** (Temurin is fine).
3. **IntelliJ IDEA** (Community works for Kotlin and Spring Boot).
4. **A database viewer**: DBeaver (free) or pgAdmin.
5. **Git**.

You do not install Postgres or Redis directly on your machine.

## Files in this folder
- `docker-compose.yml`: Postgres 16, Redis 7, MailHog (catches emails locally).
- `.env.example`: copy to `.env` and change the passwords.
- `V1` to `V5` `.sql`: put them in the Spring Boot project at `src/main/resources/db/migration/`.

## Steps
1. Copy `docker-compose.yml` and `.env.example` to the backend project root. Rename `.env.example` to `.env`.
2. Start the services: `docker compose up -d`
3. Check they are healthy: `docker compose ps`
4. Create the Spring Boot project with: Kotlin, Gradle Kotlin DSL, Spring Web, Spring Security, OAuth2 Resource Server, Spring Data JPA, Validation, Flyway, PostgreSQL Driver, Spring Data Redis, Spring Boot Actuator, Mail.
5. Add Flyway for PostgreSQL: `org.flywaydb:flyway-database-postgresql`.
6. Put the five SQL files in `src/main/resources/db/migration/`. Names must stay exactly `V1__foundation.sql`, `V2__auth_users_invitations.sql`, and so on.
7. In `application-local.yml` set:
   - datasource URL `jdbc:postgresql://localhost:5432/clinic`, user and password from `.env`
   - `spring.jpa.hibernate.ddl-auto: validate`
   - `spring.flyway.enabled: true`
   - Redis host `localhost`, port `6379`
   - mail host `localhost`, port `1025`
8. Run the app. Flyway applies V1 to V5 on the empty database.

## Handy addresses
- Postgres: `localhost:5432`, database `clinic`
- Redis: `localhost:6379`
- MailHog inbox (see OTP and invitation emails): http://localhost:8025

## Everyday commands
- Stop: `docker compose down`
- Wipe the database and start clean: `docker compose down -v` then `docker compose up -d`
- Open a SQL shell: `docker compose exec postgres psql -U clinic -d clinic`

## Notes
- Data lives in a Docker volume, so it survives restarts but not `down -v`.
- Never commit `.env`. Add it to `.gitignore`.
- Seed the first manager with a script or Spring command (Phase 1), not with SQL you keep in the repo, because it contains a password hash.
- For staging on a free tier, the same migrations run unchanged on Neon or Supabase Postgres. Check that the extension `btree_gist` is allowed there (V1 needs it); both support it.
