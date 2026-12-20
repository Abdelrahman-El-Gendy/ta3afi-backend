# Phase 3: Booking, Scheduling, Sessions

Prerequisite: read `00-core-rules.md`. Phases 1 and 2 must be complete and passing.

## Schema
Apply `V3__booking_sessions.sql`. See `06-database-design.md` (service-layer rules 3 to 6, 9).

## Scope

### Scheduling
- Doctor shifts and slots; the slot is the core unit of the system
- Branch-wide holidays close booking automatically
- Equipment as its own entity (name, count, status). A session can require equipment and cannot be booked if the equipment is busy or broken. Only managers, or assistants granted the permission, manage equipment.

### Booking
- Advance booking by patients, with two paths: choose a specific doctor, or describe the condition and receive suggested doctors
- Suggestions are based on doctor specialty and availability. This phase can ship a simple rule-based matcher behind an interface; the AI version arrives in Phase 5. Suggestions only: the patient or manager confirms.
- The manager can assign or reassign manually
- Booking is confirmed by the server only, with conflict protection (unique constraint plus a transactional check)
- Waiting list: cancelled slots can be offered to waiting patients
- Cancellation frees the slot automatically

### Sessions and treatment
- Session records: the doctor's clinical notes (visible only to the treating doctor)
- Treatment plan made of steps (exercises, number of sessions, follow-up dates)
- Patient adherence tracker: the patient marks completed steps; the doctor sees the adherence percentage; both get reminders when something is missed
- Patient history across doctors; progress metrics (pain level, range of motion) per session
- Referral: the doctor proposes a referral to another doctor, the manager approves and reassigns
- Doctor personal stats (sessions count, average rating)

### Patient health profile
- Allergies, past surgeries, current medications
- Encrypted at rest, visible to the treating doctor only

### Visibility rules
- Patient: sees the treatment plan
- Manager: sees summaries only; full details only when a complaint exists
- Assistant: sees the schedule only (who, when, which device), never medical content
- Every read of medical data is logged by the AOP sensitive-access aspect

### QR scan
- The assistant scans a patient's QR; the backend returns the patient's assignment (doctor and time) and records the arrival

### Scheduled jobs (ShedLock)
- Appointment reminder one day before a session: push to the patient asking to confirm or cancel
- Second reminder if there is no reply; if still none, mark the appointment `UNCONFIRMED` and surface it to the manager
- Fully automated, with no human step

## Done when
- Double-booking the same slot concurrently is proven impossible by a test
- Visibility rules per role are covered by security tests
- All Definition of Done items in `00-core-rules.md` are met
