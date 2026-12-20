-- =====================================================================
-- V4: Branch settings, compensation, payments (+gateway webhooks),
--     attendance + geofence consent, lateness penalties, leave,
--     ratings, complaints.
-- =====================================================================

-- Manager-controlled settings, one row per branch. Every change is audit-logged by the AOP aspect.
CREATE TABLE branch_settings (
  branch_id                    uuid PRIMARY KEY REFERENCES branches(id),
  grace_period_minutes         smallint      NOT NULL DEFAULT 5  CHECK (grace_period_minutes >= 0),
  default_late_rate_per_minute numeric(10,2) NOT NULL DEFAULT 0  CHECK (default_late_rate_per_minute >= 0),
  max_daily_deduction          numeric(12,2) CHECK (max_daily_deduction >= 0),
  deposit_refund_policy        text          NOT NULL DEFAULT 'BEFORE_CUTOFF'
                               CHECK (deposit_refund_policy IN ('ALWAYS','BEFORE_CUTOFF','NEVER')),
  cancellation_cutoff_hours    smallint      NOT NULL DEFAULT 24 CHECK (cancellation_cutoff_hours >= 0),
  reminder_lead_hours          smallint      NOT NULL DEFAULT 24 CHECK (reminder_lead_hours > 0),
  second_reminder_lead_hours   smallint      NOT NULL DEFAULT 6  CHECK (second_reminder_lead_hours > 0),
  geofence_lat                 numeric(9,6),
  geofence_lng                 numeric(9,6),
  geofence_radius_m            integer       NOT NULL DEFAULT 100 CHECK (geofence_radius_m > 0),
  updated_by                   uuid          REFERENCES users(id),
  created_at                   timestamptz   NOT NULL DEFAULT now(),
  updated_at                   timestamptz   NOT NULL DEFAULT now()
);

-- Sensitive: visible to MANAGER only. History kept; effective ranges cannot overlap.
CREATE TABLE staff_compensation (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id               uuid          NOT NULL REFERENCES users(id),
  late_rate_per_minute  numeric(10,2) CHECK (late_rate_per_minute >= 0),   -- overrides branch default when set
  monthly_salary        numeric(12,2) CHECK (monthly_salary >= 0),
  effective_from        date          NOT NULL,
  effective_to          date,
  created_by            uuid          REFERENCES users(id),
  created_at            timestamptz   NOT NULL DEFAULT now(),
  updated_at            timestamptz   NOT NULL DEFAULT now(),
  CHECK (effective_to IS NULL OR effective_to > effective_from),
  CONSTRAINT staff_compensation_no_overlap
    EXCLUDE USING gist (user_id WITH =, daterange(effective_from, effective_to, '[)') WITH &&)
);

-- Every money movement is its own row. Card data is NEVER stored; the gateway handles it.
CREATE TABLE payments (
  id                      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  receipt_no              bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
  branch_id               uuid          NOT NULL REFERENCES branches(id),
  appointment_id          uuid          NOT NULL REFERENCES appointments(id),
  patient_id              uuid          NOT NULL REFERENCES users(id),
  kind                    text          NOT NULL CHECK (kind IN ('DEPOSIT','PARTIAL','FULL','REFUND')),
  method                  text          NOT NULL CHECK (method IN ('CASH','ONLINE')),
  channel                 text          CHECK (channel IN ('APPLE_PAY','QR','PAYMENT_PAGE')),
  amount                  numeric(12,2) NOT NULL CHECK (amount > 0),
  currency                char(3)       NOT NULL DEFAULT 'EGP',
  status                  text          NOT NULL DEFAULT 'PENDING'
                          CHECK (status IN ('PENDING','SUCCEEDED','FAILED','CANCELLED')),
  handled_by              uuid          REFERENCES users(id),     -- who received the cash / paid out the refund
  gateway                 text,                                   -- e.g. PAYMOB
  gateway_order_id        text,
  gateway_transaction_id  text,
  refund_of_payment_id    uuid          REFERENCES payments(id),
  idempotency_key         uuid,
  paid_at                 timestamptz,
  created_at              timestamptz   NOT NULL DEFAULT now(),
  updated_at              timestamptz   NOT NULL DEFAULT now(),
  created_by              uuid,
  CHECK (method <> 'CASH'   OR handled_by IS NOT NULL),
  CHECK (method <> 'ONLINE' OR gateway IS NOT NULL),
  CHECK ((kind = 'REFUND') = (refund_of_payment_id IS NOT NULL))
);
CREATE UNIQUE INDEX uq_payments_gateway_txn   ON payments (gateway, gateway_transaction_id) WHERE gateway_transaction_id IS NOT NULL;
CREATE UNIQUE INDEX uq_payments_gateway_order ON payments (gateway, gateway_order_id)       WHERE gateway_order_id IS NOT NULL;
CREATE UNIQUE INDEX uq_payments_idempotency   ON payments (patient_id, idempotency_key)     WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_payments_appointment ON payments (appointment_id);
CREATE INDEX idx_payments_branch_time ON payments (branch_id, paid_at DESC);
CREATE INDEX idx_payments_patient     ON payments (patient_id, created_at DESC);

-- Raw gateway callbacks. Unique event id makes webhook handling idempotent.
CREATE TABLE payment_webhook_events (
  id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  gateway           text        NOT NULL,
  event_id          text        NOT NULL,
  event_type        text,
  payload           jsonb       NOT NULL,
  signature_valid   boolean     NOT NULL,
  received_at       timestamptz NOT NULL DEFAULT now(),
  processed_at      timestamptz,
  processing_error  text,
  UNIQUE (gateway, event_id)
);

-- Location tracking only with explicit consent.
CREATE TABLE location_consents (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id         uuid        NOT NULL REFERENCES users(id),
  policy_version  text        NOT NULL,
  consented_at    timestamptz NOT NULL DEFAULT now(),
  revoked_at      timestamptz
);
CREATE UNIQUE INDEX uq_location_consent_active ON location_consents (user_id) WHERE revoked_at IS NULL;

CREATE TABLE leave_requests (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id       uuid        NOT NULL REFERENCES branches(id),
  requester_id    uuid        NOT NULL REFERENCES users(id),
  leave_type      text        NOT NULL DEFAULT 'ANNUAL' CHECK (leave_type IN ('ANNUAL','SICK','UNPAID','OTHER')),
  start_date      date        NOT NULL,
  end_date        date        NOT NULL,
  reason          text,
  status          text        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','DECLINED','CANCELLED')),
  decided_by      uuid        REFERENCES users(id),
  decided_at      timestamptz,
  decline_reason  text,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  CHECK (end_date >= start_date),
  CHECK (status <> 'DECLINED' OR (decline_reason IS NOT NULL AND length(btrim(decline_reason)) > 0)),
  CHECK (status IN ('PENDING','CANCELLED') OR (decided_by IS NOT NULL AND decided_at IS NOT NULL)),
  CONSTRAINT leave_no_overlap
    EXCLUDE USING gist (requester_id WITH =, daterange(start_date, end_date, '[]') WITH &&)
    WHERE (status IN ('PENDING','APPROVED'))
);
CREATE INDEX idx_leave_pending ON leave_requests (branch_id, created_at) WHERE status = 'PENDING';
CREATE INDEX idx_leave_requester ON leave_requests (requester_id, start_date DESC);

-- Official times are SERVER time. Only an "inside the zone" flag is stored, never raw coordinates.
CREATE TABLE attendance_records (
  id                     uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id              uuid        NOT NULL REFERENCES branches(id),
  user_id                uuid        NOT NULL REFERENCES users(id),
  work_date              date        NOT NULL,
  shift_start            time        NOT NULL,      -- snapshot of the shift that day
  shift_end              time        NOT NULL,
  check_in_at            timestamptz,
  check_in_method        text        CHECK (check_in_method IN ('GEOFENCE','MANUAL_BUTTON')),
  check_in_within_zone   boolean,
  check_out_at           timestamptz,
  check_out_method       text        CHECK (check_out_method IN ('GEOFENCE','MANUAL_BUTTON')),
  check_out_within_zone  boolean,
  status                 text        NOT NULL DEFAULT 'PENDING'
                         CHECK (status IN ('PENDING','PRESENT','LATE','ABSENT','ON_LEAVE','HOLIDAY')),
  late_minutes           integer     NOT NULL DEFAULT 0 CHECK (late_minutes >= 0),
  leave_request_id       uuid        REFERENCES leave_requests(id),
  created_at             timestamptz NOT NULL DEFAULT now(),
  updated_at             timestamptz NOT NULL DEFAULT now(),
  UNIQUE (user_id, work_date),
  CHECK (check_out_at IS NULL OR check_in_at IS NOT NULL),
  CHECK (check_out_at IS NULL OR check_out_at >= check_in_at)
);
CREATE INDEX idx_attendance_branch_date ON attendance_records (branch_id, work_date);
CREATE INDEX idx_attendance_status      ON attendance_records (branch_id, work_date) WHERE status IN ('LATE','ABSENT');

-- The system proposes; only a manager decision makes a deduction real.
CREATE TABLE lateness_penalties (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id             uuid          NOT NULL REFERENCES branches(id),
  user_id               uuid          NOT NULL REFERENCES users(id),
  attendance_id         uuid          NOT NULL UNIQUE REFERENCES attendance_records(id),
  late_minutes          integer       NOT NULL CHECK (late_minutes > 0),
  grace_minutes_applied smallint      NOT NULL CHECK (grace_minutes_applied >= 0),
  rate_applied          numeric(10,2) NOT NULL CHECK (rate_applied >= 0),
  amount                numeric(12,2) NOT NULL CHECK (amount >= 0),
  status                text          NOT NULL DEFAULT 'PROPOSED' CHECK (status IN ('PROPOSED','CONFIRMED','WAIVED')),
  warning_sent_at       timestamptz,
  decided_by            uuid          REFERENCES users(id),
  decided_at            timestamptz,
  decision_note         text,
  created_at            timestamptz   NOT NULL DEFAULT now(),
  updated_at            timestamptz   NOT NULL DEFAULT now(),
  CHECK (status = 'PROPOSED' OR (decided_by IS NOT NULL AND decided_at IS NOT NULL))
);
CREATE INDEX idx_penalties_pending ON lateness_penalties (branch_id, created_at) WHERE status = 'PROPOSED';
CREATE INDEX idx_penalties_user    ON lateness_penalties (user_id, created_at DESC);

CREATE TABLE session_feedback (
  id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id       uuid        NOT NULL REFERENCES branches(id),
  appointment_id  uuid        NOT NULL UNIQUE REFERENCES appointments(id),
  patient_id      uuid        NOT NULL REFERENCES users(id),
  doctor_id       uuid        NOT NULL REFERENCES users(id),
  rating          smallint    NOT NULL CHECK (rating BETWEEN 1 AND 5),
  comment         text,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_feedback_doctor ON session_feedback (doctor_id, created_at DESC);

CREATE TABLE complaints (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id        uuid        NOT NULL REFERENCES branches(id),
  appointment_id   uuid        NOT NULL REFERENCES appointments(id),
  patient_id       uuid        NOT NULL REFERENCES users(id),
  doctor_id        uuid        NOT NULL REFERENCES users(id),
  body             text        NOT NULL,
  status           text        NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW','UNDER_REVIEW','RESOLVED')),
  resolution_note  text,
  resolved_by      uuid        REFERENCES users(id),
  resolved_at      timestamptz,
  created_at       timestamptz NOT NULL DEFAULT now(),
  updated_at       timestamptz NOT NULL DEFAULT now(),
  CHECK (status <> 'RESOLVED'
         OR (resolution_note IS NOT NULL AND resolved_by IS NOT NULL AND resolved_at IS NOT NULL))
);
CREATE INDEX idx_complaints_open   ON complaints (branch_id, created_at DESC) WHERE status <> 'RESOLVED';
CREATE INDEX idx_complaints_doctor ON complaints (doctor_id, created_at DESC);

CREATE TABLE complaint_notes (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  complaint_id  uuid        NOT NULL REFERENCES complaints(id),
  author_id     uuid        NOT NULL REFERENCES users(id),
  note          text        NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_complaint_notes_complaint ON complaint_notes (complaint_id, created_at);

-- Doctors read complaints ONLY through this view: no patient_id, no appointment_id.
CREATE VIEW complaints_for_doctor AS
  SELECT id, branch_id, doctor_id, body, status, created_at, updated_at
  FROM complaints;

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
