# Phase 5: Chat and AI

Prerequisite: read `00-core-rules.md`. Phases 1 to 4 must be complete and passing. This is the last and heaviest phase, so ship it only after the core product works.

## Schema
Apply `V5__chat_ai.sql`. The manager API must never read `doctor_skill_insights` or `doctor_case_aggregates`. See `06-database-design.md` (rules 10, 12).

## Scope

### Chat
- Direct messages and group rooms among manager, doctors, and assistants (patients are excluded for now; a patient-to-center chat can be decided later)
- Everyone in the internal roles can message everyone; the manager can create rooms with chosen members
- WebSocket (STOMP) for realtime; push notifications for offline users; messages stored in the backend
- Offline support: a message written offline is sent when the connection returns (idempotency key per message)
- No medical data in chat: a patient can only be referenced by an ID or short label chosen from a list, never by file or notes, and the UI shows a visible warning
- Evaluate a managed chat service instead of building from scratch, and justify the choice in `docs/decisions.md`

### AI features (behind an interface so the provider is swappable)
1. Doctor suggestions from a condition description: match by specialty and availability. Suggestion only; the patient or manager confirms. This replaces the rule-based matcher from Phase 3.
2. Doctor skill-development suggestions (courses and resources) based on aggregated, anonymized case types and outcomes. Private to the doctor, never visible to the manager, and never an evaluation of the doctor.

### AI privacy rules
- Never send patient names or identifiers to an external AI service
- Work on aggregated and anonymized data only
- Log AI calls without logging their sensitive content

## Done when
- Messages flow in realtime between two clients and queue correctly when one is offline
- A test proves that no patient identifiers reach the AI provider interface
- The skill-development data is inaccessible to the manager, proven by a security test
- All Definition of Done items in `00-core-rules.md` are met
