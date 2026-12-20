# Database Design: Physiotherapy Center

The SQL in `V1` to `V5` is the source of truth. This file explains it. If the two ever disagree, the SQL wins; fix this file.

All five migrations were applied to a real PostgreSQL 16 instance and the key constraints were tested (double booking, overlapping slots, one active assistant link, decline reason, overlapping leave, append-only audit log).

## 1. Conventions
- PostgreSQL 16, Flyway migrations named `V<n>__<name>.sql`. Never edit a migration that has been applied anywhere; add a new one.
- UUID primary keys (`gen_random_uuid()`), `timestamptz` in UTC.
- Enums are `text` with a `CHECK` list. Adding a value is one small migration; native `ENUM` types are painful to change.
- `branch_id` on every aggregate root. Child rows (steps, notes, members) inherit the branch through their parent.
- Soft delete (`deleted_at`) on users, equipment, schedules, holidays, rooms. Partial unique indexes ignore deleted rows.
- `updated_at` is set by a database trigger on every table that has it. This also powers incremental sync (`updated_since`).
- Money is `numeric(12,2)`. Never `float`.
- Redis holds OTPs (hashed, TTL, attempt counter) and rate-limit counters. Invitation codes are in Postgres because they live for days.

## 2. Tables by phase

### V1 Foundation
| Table | Purpose |
|---|---|
| `branches` | One row now, many later. Timezone and currency per branch. |
| `audit_log` | Who did what to which entity. Append-only (trigger blocks UPDATE and DELETE). |
| `sensitive_access_log` | Every read of a patient's medical data. Append-only. |
| `shedlock` | Lock table so cron jobs never run twice. |

### V2 Users, invitations, approvals
| Table | Purpose |
|---|---|
| `users` | All four roles. `status`: PENDING, APPROVED, VERIFIED, DECLINED, SUSPENDED. |
| `staff_profiles` | Doctor and assistant data: seniority, shift, join date, expected promotion. |
| `patient_profiles` | Date of birth, gender, emergency contact. |
| `patient_health_profiles` | Allergies, surgeries, medications. Encrypted columns (`*_enc`). |
| `specialties`, `doctor_specialties` | Specialty lookup and many-to-many to doctors, one primary each. |
| `doctor_assistants` | Link table. DB guarantees one active doctor per assistant; "one assistant per doctor" is a service rule so you can relax it later. |
| `invitations` | Hashed one-time code, bound to email, role, branch. Expire, use, revoke. |
| `user_approvals` | Manager decision history. A decline requires a reason (CHECK). |
| `refresh_tokens` | Rotating tokens with `family_id` for reuse detection. |
| `permissions`, `user_permissions` | Grantable permissions (for example `EQUIPMENT_MANAGE`). |
| `user_qr_codes` | Short-lived random QR tokens, hashed. |
| `device_tokens` | FCM tokens per device. |
| `notifications` | In-app inbox; push is a copy. |
| `idempotency_keys` | Safe retries for offline writes. |
| `data_deletion_requests` | Account and data deletion workflow. |

### V3 Booking, sessions
| Table | Purpose |
|---|---|
| `doctor_schedules` | Weekly pattern per doctor. A job generates concrete slots from it. |
| `branch_holidays` | Closed days for the whole branch. |
| `slots` | The core unit. An exclusion constraint makes overlapping slots for one doctor impossible. |
| `equipment`, `appointment_equipment` | Devices and which appointment needs which. |
| `appointments` | The booking. Partial unique index allows only one live appointment per slot. |
| `appointment_events` | State history per appointment. |
| `appointment_readiness` | Assistant marks device and room ready. |
| `waiting_list` | Patients waiting for a cancelled slot. |
| `referrals` | Doctor proposes, manager approves. |
| `treatment_sessions` | One per delivered session. Encrypted clinical notes plus a `manager_summary`. |
| `treatment_plans`, `treatment_plan_steps` | Plan and its exercises, session counts, follow-ups. |
| `step_completions` | Adherence tracker. `client_uuid` makes offline retries safe. |
| `progress_metrics` | Pain level, range of motion, for charts. |
| `assistant_tasks` | Doctor-to-assistant to-do list. |

### V4 Payments, attendance, leave, complaints
| Table | Purpose |
|---|---|
| `branch_settings` | Grace period, per-minute rate, refund policy, reminder timing, geofence center and radius. |
| `staff_compensation` | Salary and rate per person with history. Manager only. |
| `payments` | One row per money movement: deposit, partial, full, refund. Cash or online. |
| `payment_webhook_events` | Raw gateway callbacks, unique per event for idempotency. |
| `location_consents` | Geofence tracking only with consent. |
| `leave_requests` | Dates, reason, status, mandatory decline reason, no overlapping active requests. |
| `attendance_records` | One per user per day, server-time check-in and out, only an inside-zone flag (no raw coordinates). |
| `lateness_penalties` | System proposes; a manager confirms or waives. |
| `session_feedback` | Rating per appointment. |
| `complaints`, `complaint_notes` | Complaint with resolution workflow. |
| `complaints_for_doctor` (view) | What a doctor may read: no patient or appointment id. |

### V5 Chat and AI
| Table | Purpose |
|---|---|
| `chat_rooms`, `chat_room_members`, `chat_messages` | DMs and groups among manager, doctors, assistants. `direct_key` prevents duplicate DMs. |
| `doctor_case_aggregates` | Anonymized statistics only. |
| `doctor_skill_insights` | Private to the doctor. Courses and resources, never an evaluation. |
| `ai_request_logs` | Metadata of AI calls, never the content. |

## 3. Relationship map (core)

```mermaid
erDiagram
  branches ||--o{ users : has
  users ||--o| staff_profiles : "doctor/assistant"
  users ||--o| patient_profiles : patient
  users ||--o| patient_health_profiles : "encrypted"
  users ||--o{ doctor_specialties : has
  specialties ||--o{ doctor_specialties : in
  users ||--o{ doctor_assistants : "doctor_id / assistant_id"
  users ||--o{ invitations : "created_by"
  users ||--o{ user_permissions : granted
  permissions ||--o{ user_permissions : in
  users ||--o{ slots : "doctor"
  slots ||--o| appointments : "one live booking"
  users ||--o{ appointments : "patient / doctor"
  appointments ||--o{ appointment_equipment : needs
  equipment ||--o{ appointment_equipment : used
  appointments ||--o| treatment_sessions : produces
  users ||--o{ treatment_plans : "patient / doctor"
  treatment_plans ||--o{ treatment_plan_steps : has
  treatment_plan_steps ||--o{ step_completions : done
  appointments ||--o{ payments : paid_by
  appointments ||--o| session_feedback : rated
  appointments ||--o{ complaints : about
  users ||--o{ leave_requests : requests
  users ||--o{ attendance_records : daily
  attendance_records ||--o| lateness_penalties : may_cause
  chat_rooms ||--o{ chat_room_members : has
  chat_rooms ||--o{ chat_messages : contains
```

## 4. Rules the database enforces on its own
- Two live appointments on one slot: impossible (`uq_appointments_live_slot`). Cancelling frees the slot for rebooking.
- Overlapping slots for one doctor: impossible (`slots_no_overlap`).
- Assistant with two active doctors: impossible (`uq_active_assistant_link`).
- Duplicate email among live accounts: impossible, case-insensitive (`uq_users_email_active`).
- One open invitation per email (`uq_open_invitation_email`).
- Declined approval or leave without a reason: impossible (CHECK).
- Overlapping pending or approved leave for one person: impossible (`leave_no_overlap`).
- Overlapping compensation periods for one person: impossible.
- A cash payment without a receiver, or an online payment without a gateway: impossible.
- Same gateway transaction or webhook event processed twice: impossible (unique indexes).
- Editing or deleting the audit logs: impossible (trigger).
- Pain level outside 0 to 10, rating outside 1 to 5: impossible.

## 5. Rules the service layer must enforce (the database cannot)
1. Only roles `DOCTOR` and `ASSISTANT` get `staff_profiles` rows; only `PATIENT` gets `patient_profiles`.
2. One assistant per doctor for now (check before inserting into `doctor_assistants`).
3. `appointments.amount_paid` and `payment_status` are recomputed from `payments` in the same transaction as every payment change.
4. Equipment availability: sum of overlapping `appointment_equipment.quantity` must not exceed `equipment.total_count`, and status must be `AVAILABLE`. Check inside the booking transaction with a row lock on the equipment row.
5. A booking must use an `OPEN` slot, then set it to `BOOKED` in the same transaction.
6. Slot generation skips branch holidays and approved leave; approving leave closes slots (`closed_reason = LEAVE`) and moves appointments to `REASSIGN_NEEDED`.
7. A complaint must belong to the patient's own completed appointment; one rating per appointment.
8. Doctors read complaints only through `complaints_for_doctor`. Never expose `patient_id`.
9. Treatment notes and health profiles are readable only by the treating doctor: someone with an appointment or session with that patient (`idx_appointments_doctor_patient`). Every read writes to `sensitive_access_log`.
10. The manager API never queries `doctor_skill_insights` or `doctor_case_aggregates`.
11. Attendance times are server time. Late minutes = check-in minus shift start minus grace. Leave days become `ON_LEAVE`, never `ABSENT`.
12. Chat members must be MANAGER, DOCTOR or ASSISTANT. Direct rooms use `direct_key = least(a,b) || ':' || greatest(a,b)`.
13. The first manager is created by a seed script, never by public signup.

## 6. Deletion rules
- Users: soft delete. Appointments, sessions, payments, and audit rows keep pointing at them, so history survives. No `ON DELETE CASCADE` on any user reference.
- `ON DELETE CASCADE` is used only for pure children: doctor specialties, plan steps, appointment equipment, readiness.
- Data-deletion request (privacy law): anonymize the user row (name, email, phone to placeholders, which also frees the email), delete the health profile, QR codes, device tokens and refresh tokens, and keep financial and session records with the anonymized user. Finance records usually must be kept by law; confirm local rules before launch.

## 7. Redis keys (not in Postgres)
- `otp:{userId}:{purpose}`: hashed OTP, TTL 10 minutes
- `otp-attempts:{userId}:{purpose}`: attempt counter, same TTL
- `rl:{endpoint}:{ip}` and `rl:{endpoint}:{account}`: rate-limit counters

## 8. Offline-first and sync
- Every syncable table has `updated_at` (trigger-maintained) and an index on it where listed. Clients call `GET ...?updated_since=<timestamp>`.
- Deleted rows stay as soft-deleted rows so clients learn about the deletion. Tables without `deleted_at` use status values instead.
- Offline writes carry a client-generated UUID: `appointments.idempotency_key`, `step_completions.client_uuid`, `chat_messages.client_message_id`, `payments.idempotency_key`, plus the generic `idempotency_keys` table.
- Server-confirmed only: booking, payments, approvals. Offline clients queue the request and retry; the server answers with the final result.
- Appointments have a `version` column for optimistic locking.

## 9. Known limits and decisions to revisit
- `slots` are generated rows. For years of data, add partitioning or purge old OPEN slots.
- Equipment uses a count and a single status for all units. If you need per-unit tracking (serial numbers), add an `equipment_units` table later.
- `treatment_sessions.manager_summary` is written by the doctor; decide in the product whether it is required.
- Encryption keys: columns store `encryption_key_version`. Key storage and rotation (for example a KMS or env-based key ring) is an application task, not covered by SQL.
- Hot-path indexes were chosen from the planned queries, not measured. Run `EXPLAIN` on real data before launch.
