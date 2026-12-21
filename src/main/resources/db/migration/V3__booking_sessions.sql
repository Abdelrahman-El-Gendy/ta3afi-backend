-- =====================================================================
-- V3: Scheduling, equipment, appointments, treatment sessions & plans,
--     adherence, progress metrics, referrals, waiting list, assistant tasks.
-- =====================================================================

-- Weekly working pattern per doctor. Concrete slots are generated from it by a job.
CREATE TABLE doctor_schedules (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id     uuid        NOT NULL REFERENCES branches(id),
  doctor_id     uuid        NOT NULL REFERENCES users(id),
  weekday       smallint    NOT NULL CHECK (weekday BETWEEN 1 AND 7),   -- ISO: 1 = Monday
  start_time    time        NOT NULL,
  end_time      time        NOT NULL,
  slot_minutes  smallint    NOT NULL CHECK (slot_minutes BETWEEN 10 AND 240),
  valid_from    date        NOT NULL DEFAULT current_date,
  valid_to      date,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now(),
  created_by    uuid,
  deleted_at    timestamptz,
  CHECK (end_time > start_time),
  CHECK (valid_to IS NULL OR valid_to >= valid_from)
);
CREATE INDEX idx_doctor_schedules_doctor ON doctor_schedules (doctor_id, weekday) WHERE deleted_at IS NULL;

CREATE TABLE branch_holidays (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id     uuid        NOT NULL REFERENCES branches(id),
  holiday_date  date        NOT NULL,
  name          text        NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now(),
  created_by    uuid,
  deleted_at    timestamptz
);
CREATE UNIQUE INDEX uq_branch_holiday_day ON branch_holidays (branch_id, holiday_date) WHERE deleted_at IS NULL;

-- The slot is the core unit. A doctor can never have two overlapping slots.
CREATE TABLE slots (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id     uuid        NOT NULL REFERENCES branches(id),
  doctor_id     uuid        NOT NULL REFERENCES users(id),
  starts_at     timestamptz NOT NULL,
  ends_at       timestamptz NOT NULL,
  status        text        NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','BOOKED','CLOSED')),
  closed_reason text        CHECK (closed_reason IN ('LEAVE','HOLIDAY','MANUAL','SCHEDULE_CHANGE')),
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now(),
  CHECK (ends_at > starts_at),
  CHECK (status <> 'CLOSED' OR closed_reason IS NOT NULL),
  CONSTRAINT slots_no_overlap
    EXCLUDE USING gist (doctor_id WITH =, tstzrange(starts_at, ends_at) WITH &&)
);
CREATE INDEX idx_slots_open_by_doctor ON slots (doctor_id, starts_at) WHERE status = 'OPEN';
CREATE INDEX idx_slots_branch_time    ON slots (branch_id, starts_at);

CREATE TABLE equipment (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id    uuid        NOT NULL REFERENCES branches(id),
  name         text        NOT NULL,
  description  text,
  total_count  integer     NOT NULL DEFAULT 1 CHECK (total_count >= 0),
  status       text        NOT NULL DEFAULT 'AVAILABLE' CHECK (status IN ('AVAILABLE','MAINTENANCE','BROKEN')),
  created_at   timestamptz NOT NULL DEFAULT now(),
  updated_at   timestamptz NOT NULL DEFAULT now(),
  created_by   uuid,
  deleted_at   timestamptz
);
CREATE UNIQUE INDEX uq_equipment_name ON equipment (branch_id, lower(name)) WHERE deleted_at IS NULL;

CREATE TABLE appointments (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id             uuid        NOT NULL REFERENCES branches(id),
  patient_id            uuid        NOT NULL REFERENCES users(id),
  doctor_id             uuid        NOT NULL REFERENCES users(id),
  slot_id               uuid        REFERENCES slots(id),
  specialty_id          smallint    REFERENCES specialties(id),
  status                text        NOT NULL DEFAULT 'BOOKED'
                        CHECK (status IN ('BOOKED','CONFIRMED','UNCONFIRMED','ARRIVED','IN_PROGRESS',
                                          'COMPLETED','CANCELLED','NO_SHOW','REASSIGN_NEEDED')),
  booked_via            text        NOT NULL CHECK (booked_via IN ('PATIENT_DIRECT','PATIENT_AI_SUGGESTION','MANAGER')),
  booked_by             uuid        REFERENCES users(id),
  condition_description text,                          -- free text from the patient; treat as sensitive
  price                 numeric(12,2) NOT NULL DEFAULT 0 CHECK (price >= 0),
  amount_paid           numeric(12,2) NOT NULL DEFAULT 0 CHECK (amount_paid >= 0),   -- maintained from payments, same transaction
  payment_status        text        NOT NULL DEFAULT 'UNPAID' CHECK (payment_status IN ('UNPAID','PARTIAL','PAID')),
  confirmed_at          timestamptz,
  reminder_count        smallint    NOT NULL DEFAULT 0,
  last_reminder_at      timestamptz,
  arrived_at            timestamptz,
  arrival_recorded_by   uuid        REFERENCES users(id),
  cancelled_at          timestamptz,
  cancelled_by          uuid        REFERENCES users(id),
  cancel_reason         text,
  idempotency_key       uuid,
  version               bigint      NOT NULL DEFAULT 0,      -- optimistic locking
  created_at            timestamptz NOT NULL DEFAULT now(),
  updated_at            timestamptz NOT NULL DEFAULT now(),
  created_by            uuid,
  CHECK (slot_id IS NOT NULL OR status IN ('CANCELLED','REASSIGN_NEEDED'))
);
-- THE double-booking guard: one live appointment per slot.
CREATE UNIQUE INDEX uq_appointments_live_slot ON appointments (slot_id)
  WHERE slot_id IS NOT NULL AND status NOT IN ('CANCELLED','NO_SHOW','REASSIGN_NEEDED');
CREATE UNIQUE INDEX uq_appointments_idempotency ON appointments (patient_id, idempotency_key)
  WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_appointments_patient        ON appointments (patient_id, created_at DESC);
CREATE INDEX idx_appointments_doctor_status  ON appointments (doctor_id, status);
CREATE INDEX idx_appointments_doctor_patient ON appointments (doctor_id, patient_id);   -- treating-doctor access check
CREATE INDEX idx_appointments_branch_status  ON appointments (branch_id, status);
CREATE INDEX idx_appointments_updated_at     ON appointments (updated_at);

-- Equipment needed by an appointment. Count availability is checked in the booking transaction.
CREATE TABLE appointment_equipment (
  appointment_id  uuid    NOT NULL REFERENCES appointments(id) ON DELETE CASCADE,
  equipment_id    uuid    NOT NULL REFERENCES equipment(id),
  quantity        integer NOT NULL DEFAULT 1 CHECK (quantity > 0),
  PRIMARY KEY (appointment_id, equipment_id)
);
CREATE INDEX idx_appt_equipment_equipment ON appointment_equipment (equipment_id);

CREATE TABLE appointment_events (
  id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  appointment_id  uuid        NOT NULL REFERENCES appointments(id),
  event_type      text        NOT NULL,     -- BOOKED, CONFIRMED, REASSIGNED, CANCELLED, REMINDER_SENT ...
  from_status     text,
  to_status       text,
  actor_id        uuid,
  details         jsonb       NOT NULL DEFAULT '{}'::jsonb,
  created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_appointment_events_appt ON appointment_events (appointment_id, created_at);

-- Assistant marks device/room ready before the patient enters.
CREATE TABLE appointment_readiness (
  appointment_id  uuid PRIMARY KEY REFERENCES appointments(id) ON DELETE CASCADE,
  equipment_ready boolean     NOT NULL DEFAULT false,
  room_ready      boolean     NOT NULL DEFAULT false,
  marked_by       uuid        REFERENCES users(id),
  marked_at       timestamptz,
  updated_at      timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE waiting_list (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id         uuid        NOT NULL REFERENCES branches(id),
  patient_id        uuid        NOT NULL REFERENCES users(id),
  doctor_id         uuid        REFERENCES users(id),
  specialty_id      smallint    REFERENCES specialties(id),
  preferred_from    date,
  preferred_to      date,
  status            text        NOT NULL DEFAULT 'WAITING'
                    CHECK (status IN ('WAITING','OFFERED','BOOKED','EXPIRED','CANCELLED')),
  offered_slot_id   uuid        REFERENCES slots(id),
  offered_at        timestamptz,
  offer_expires_at  timestamptz,
  created_at        timestamptz NOT NULL DEFAULT now(),
  updated_at        timestamptz NOT NULL DEFAULT now(),
  CHECK (preferred_from IS NULL OR preferred_to IS NULL OR preferred_to >= preferred_from)
);
CREATE INDEX idx_waiting_list_open ON waiting_list (branch_id, created_at) WHERE status IN ('WAITING','OFFERED');

CREATE TABLE referrals (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id        uuid        NOT NULL REFERENCES branches(id),
  patient_id       uuid        NOT NULL REFERENCES users(id),
  from_doctor_id   uuid        NOT NULL REFERENCES users(id),
  to_doctor_id     uuid        REFERENCES users(id),
  to_specialty_id  smallint    REFERENCES specialties(id),
  reason           text        NOT NULL,       -- keep non-clinical-detail; manager reads this
  status           text        NOT NULL DEFAULT 'PROPOSED'
                   CHECK (status IN ('PROPOSED','APPROVED','REJECTED','COMPLETED')),
  decided_by       uuid        REFERENCES users(id),
  decided_at       timestamptz,
  decision_note    text,
  created_at       timestamptz NOT NULL DEFAULT now(),
  updated_at       timestamptz NOT NULL DEFAULT now(),
  created_by       uuid,
  CHECK (to_doctor_id IS NOT NULL OR to_specialty_id IS NOT NULL),
  CHECK (to_doctor_id IS NULL OR to_doctor_id <> from_doctor_id)
);
CREATE INDEX idx_referrals_status ON referrals (branch_id, status);

-- One row per delivered session. Clinical notes are encrypted; the manager only ever sees manager_summary.
CREATE TABLE treatment_sessions (
  id                      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id               uuid        NOT NULL REFERENCES branches(id),
  appointment_id          uuid        NOT NULL UNIQUE REFERENCES appointments(id),
  patient_id              uuid        NOT NULL REFERENCES users(id),
  doctor_id               uuid        NOT NULL REFERENCES users(id),
  started_at              timestamptz,
  ended_at                timestamptz,
  clinical_notes_enc      bytea,
  encryption_key_version  smallint    NOT NULL DEFAULT 1,
  manager_summary         text,
  created_at              timestamptz NOT NULL DEFAULT now(),
  updated_at              timestamptz NOT NULL DEFAULT now(),
  created_by              uuid,
  CHECK (ended_at IS NULL OR started_at IS NULL OR ended_at >= started_at)
);
CREATE INDEX idx_treatment_sessions_patient ON treatment_sessions (patient_id, created_at DESC);
CREATE INDEX idx_treatment_sessions_doctor  ON treatment_sessions (doctor_id, created_at DESC);

CREATE TABLE treatment_plans (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id             uuid        NOT NULL REFERENCES branches(id),
  patient_id            uuid        NOT NULL REFERENCES users(id),
  doctor_id             uuid        NOT NULL REFERENCES users(id),
  title                 text        NOT NULL,
  status                text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','COMPLETED','CANCELLED')),
  start_date            date        NOT NULL DEFAULT current_date,
  end_date              date,
  planned_sessions      smallint    CHECK (planned_sessions > 0),
  patient_instructions  text,                               -- what the patient is allowed to read
  created_at            timestamptz NOT NULL DEFAULT now(),
  updated_at            timestamptz NOT NULL DEFAULT now(),
  created_by            uuid,
  CHECK (end_date IS NULL OR end_date >= start_date)
);
CREATE INDEX idx_treatment_plans_patient ON treatment_plans (patient_id, status);
CREATE INDEX idx_treatment_plans_doctor  ON treatment_plans (doctor_id, status);

CREATE TABLE treatment_plan_steps (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  plan_id             uuid        NOT NULL REFERENCES treatment_plans(id) ON DELETE CASCADE,
  position            integer     NOT NULL,
  step_type           text        NOT NULL CHECK (step_type IN ('EXERCISE','SESSION','FOLLOW_UP','OTHER')),
  title               text        NOT NULL,
  instructions        text,
  media_url           text,                                  -- exercise video (object storage)
  sets                smallint    CHECK (sets > 0),
  reps                smallint    CHECK (reps > 0),
  frequency_per_week  smallint    CHECK (frequency_per_week BETWEEN 1 AND 21),
  due_date            date,
  created_at          timestamptz NOT NULL DEFAULT now(),
  updated_at          timestamptz NOT NULL DEFAULT now(),
  deleted_at          timestamptz
);
CREATE INDEX idx_plan_steps_plan ON treatment_plan_steps (plan_id, position) WHERE deleted_at IS NULL;

-- Each time the patient does a step. client_uuid makes offline retries idempotent.
CREATE TABLE step_completions (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  step_id       uuid        NOT NULL REFERENCES treatment_plan_steps(id),
  patient_id    uuid        NOT NULL REFERENCES users(id),
  completed_at  timestamptz NOT NULL,
  note          text,
  client_uuid   uuid        NOT NULL UNIQUE,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_step_completions_step    ON step_completions (step_id, completed_at DESC);
CREATE INDEX idx_step_completions_patient ON step_completions (patient_id, completed_at DESC);

-- Flexible progress points for charts (pain level, range of motion, ...).
CREATE TABLE progress_metrics (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id             uuid        NOT NULL REFERENCES branches(id),
  patient_id            uuid        NOT NULL REFERENCES users(id),
  treatment_session_id  uuid        REFERENCES treatment_sessions(id),
  plan_id               uuid        REFERENCES treatment_plans(id),
  metric_type           text        NOT NULL CHECK (metric_type IN ('PAIN_LEVEL','RANGE_OF_MOTION','STRENGTH','OTHER')),
  body_area             text,
  value                 numeric(8,2) NOT NULL,
  unit                  text,
  recorded_by           uuid        REFERENCES users(id),
  recorded_at           timestamptz NOT NULL DEFAULT now(),
  created_at            timestamptz NOT NULL DEFAULT now(),
  updated_at            timestamptz NOT NULL DEFAULT now(),
  CHECK (metric_type <> 'PAIN_LEVEL' OR value BETWEEN 0 AND 10)
);
CREATE INDEX idx_progress_metrics_patient ON progress_metrics (patient_id, metric_type, recorded_at);

-- Doctor hands small tasks to their assistant.
CREATE TABLE assistant_tasks (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id     uuid        NOT NULL REFERENCES branches(id),
  assigned_by   uuid        NOT NULL REFERENCES users(id),
  assistant_id  uuid        NOT NULL REFERENCES users(id),
  title         text        NOT NULL,
  details       text,
  due_at        timestamptz,
  status        text        NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','DONE','CANCELLED')),
  done_at       timestamptz,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_assistant_tasks_open ON assistant_tasks (assistant_id, due_at) WHERE status = 'OPEN';

DO $$
DECLARE t record;
BEGIN
  FOR t IN
    SELECT c.table_name
    FROM information_schema.columns c
    JOIN information_schema.tables tb
      ON tb.table_schema = c.table_schema AND tb.table_name = c.table_name
    WHERE c.table_schema = current_schema()
      AND c.column_name = 'updated_at'
      AND tb.table_type = 'BASE TABLE'
  LOOP
    EXECUTE format('DROP TRIGGER IF EXISTS trg_set_updated_at ON %I', t.table_name);
    EXECUTE format('CREATE TRIGGER trg_set_updated_at BEFORE UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION set_updated_at()', t.table_name);
  END LOOP;
END $$;
