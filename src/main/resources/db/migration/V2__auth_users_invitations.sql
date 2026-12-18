-- =====================================================================
-- V2: Users, roles, staff/patient profiles, invitations, approvals,
--     tokens, grantable permissions, QR, devices, notifications,
--     idempotency, data deletion.
-- NOTE: OTP codes live in Redis (hashed, short TTL, attempt counter),
--       not in Postgres. Invitation codes live here (multi-day lifetime).
-- =====================================================================

CREATE TABLE users (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id          uuid        NOT NULL REFERENCES branches(id),
  role               text        NOT NULL CHECK (role IN ('MANAGER','DOCTOR','ASSISTANT','PATIENT')),
  status             text        NOT NULL DEFAULT 'PENDING'
                     CHECK (status IN ('PENDING','APPROVED','VERIFIED','DECLINED','SUSPENDED')),
  email              text        NOT NULL,
  password_hash      text        NOT NULL,
  first_name         text        NOT NULL,
  last_name          text        NOT NULL,
  phone              text,
  preferred_locale   text        NOT NULL DEFAULT 'ar' CHECK (preferred_locale IN ('ar','en')),
  email_verified_at  timestamptz,
  last_login_at      timestamptz,
  failed_login_count integer     NOT NULL DEFAULT 0 CHECK (failed_login_count >= 0),
  locked_until       timestamptz,
  created_at         timestamptz NOT NULL DEFAULT now(),
  updated_at         timestamptz NOT NULL DEFAULT now(),
  created_by         uuid,
  deleted_at         timestamptz
);
-- Email is unique among live accounts (deleted accounts are anonymized, freeing the email).
CREATE UNIQUE INDEX uq_users_email_active ON users (lower(email)) WHERE deleted_at IS NULL;
CREATE INDEX idx_users_branch_role_status ON users (branch_id, role, status) WHERE deleted_at IS NULL;
CREATE INDEX idx_users_updated_at ON users (updated_at);

-- Doctor and Assistant share one profile (one signup flow, role differs only).
CREATE TABLE staff_profiles (
  user_id                  uuid PRIMARY KEY REFERENCES users(id),
  seniority                text NOT NULL CHECK (seniority IN ('INTERN','JUNIOR','MID','SENIOR','CONSULTANT')),
  shift_start              time NOT NULL,
  shift_end                time NOT NULL,
  join_date                date NOT NULL,
  expected_promotion_date  date,
  created_at               timestamptz NOT NULL DEFAULT now(),
  updated_at               timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE patient_profiles (
  user_id                 uuid PRIMARY KEY REFERENCES users(id),
  date_of_birth           date,
  gender                  text CHECK (gender IN ('MALE','FEMALE')),
  emergency_contact_name  text,
  emergency_contact_phone text,
  created_at              timestamptz NOT NULL DEFAULT now(),
  updated_at              timestamptz NOT NULL DEFAULT now()
);

-- Medical intake. Encrypted by the application (AES-GCM) before it reaches the database.
CREATE TABLE patient_health_profiles (
  patient_id              uuid PRIMARY KEY REFERENCES users(id),
  allergies_enc           bytea,
  past_surgeries_enc      bytea,
  medications_enc         bytea,
  encryption_key_version  smallint NOT NULL DEFAULT 1,
  created_at              timestamptz NOT NULL DEFAULT now(),
  updated_at              timestamptz NOT NULL DEFAULT now(),
  updated_by              uuid REFERENCES users(id)
);

CREATE TABLE specialties (
  id         smallint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  code       text    NOT NULL UNIQUE,
  name_en    text    NOT NULL,
  name_ar    text    NOT NULL,
  is_active  boolean NOT NULL DEFAULT true
);

CREATE TABLE doctor_specialties (
  doctor_id     uuid     NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  specialty_id  smallint NOT NULL REFERENCES specialties(id),
  is_primary    boolean  NOT NULL DEFAULT false,
  PRIMARY KEY (doctor_id, specialty_id)
);
CREATE UNIQUE INDEX uq_doctor_primary_specialty ON doctor_specialties (doctor_id) WHERE is_primary;
CREATE INDEX idx_doctor_specialties_specialty ON doctor_specialties (specialty_id);

-- Assistant <-> Doctor link. DB guarantees an assistant has at most ONE active doctor.
-- "One assistant per doctor" is enforced in the service layer so it can be relaxed later.
CREATE TABLE doctor_assistants (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  doctor_id          uuid        NOT NULL REFERENCES users(id),
  assistant_id       uuid        NOT NULL REFERENCES users(id),
  assigned_by        uuid        NOT NULL REFERENCES users(id),
  chosen_by_doctor   boolean     NOT NULL DEFAULT false,
  assigned_at        timestamptz NOT NULL DEFAULT now(),
  unassigned_at      timestamptz,
  created_at         timestamptz NOT NULL DEFAULT now(),
  updated_at         timestamptz NOT NULL DEFAULT now(),
  CHECK (doctor_id <> assistant_id)
);
CREATE UNIQUE INDEX uq_active_assistant_link ON doctor_assistants (assistant_id) WHERE unassigned_at IS NULL;
CREATE INDEX idx_active_doctor_links ON doctor_assistants (doctor_id) WHERE unassigned_at IS NULL;

CREATE TABLE invitations (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id           uuid        NOT NULL REFERENCES branches(id),
  email               text        NOT NULL,
  role                text        NOT NULL CHECK (role IN ('DOCTOR','ASSISTANT')),
  assigned_doctor_id  uuid        REFERENCES users(id),     -- only for ASSISTANT invitations
  code_hash           text        NOT NULL UNIQUE,           -- hash of the one-time code, never the code
  expires_at          timestamptz NOT NULL,
  expired_at          timestamptz,                           -- set by the expiry job
  used_at             timestamptz,
  used_by_user_id     uuid        REFERENCES users(id),
  revoked_at          timestamptz,
  revoked_by          uuid        REFERENCES users(id),
  created_by          uuid        NOT NULL REFERENCES users(id),
  created_at          timestamptz NOT NULL DEFAULT now(),
  updated_at          timestamptz NOT NULL DEFAULT now(),
  CHECK (role = 'ASSISTANT' OR assigned_doctor_id IS NULL),
  CHECK (used_at IS NULL OR revoked_at IS NULL)
);
-- One open invitation per email at a time.
CREATE UNIQUE INDEX uq_open_invitation_email
  ON invitations (lower(email))
  WHERE used_at IS NULL AND revoked_at IS NULL AND expired_at IS NULL;
CREATE INDEX idx_invitations_branch ON invitations (branch_id, created_at DESC);

-- Manager decisions on PENDING staff accounts. Decline always carries a reason.
CREATE TABLE user_approvals (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id     uuid        NOT NULL REFERENCES users(id),
  decided_by  uuid        NOT NULL REFERENCES users(id),
  decision    text        NOT NULL CHECK (decision IN ('APPROVED','DECLINED')),
  reason      text,
  decided_at  timestamptz NOT NULL DEFAULT now(),
  CHECK (decision = 'APPROVED' OR (reason IS NOT NULL AND length(btrim(reason)) > 0))
);
CREATE INDEX idx_user_approvals_user ON user_approvals (user_id, decided_at DESC);

-- Rotating refresh tokens. family_id lets us revoke the whole chain on reuse detection.
CREATE TABLE refresh_tokens (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id        uuid        NOT NULL REFERENCES users(id),
  family_id      uuid        NOT NULL,
  token_hash     text        NOT NULL UNIQUE,
  expires_at     timestamptz NOT NULL,
  revoked_at     timestamptz,
  replaced_by_id uuid        REFERENCES refresh_tokens(id),
  device_name    text,
  ip_address     inet,
  created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_refresh_tokens_user    ON refresh_tokens (user_id) WHERE revoked_at IS NULL;
CREATE INDEX idx_refresh_tokens_family  ON refresh_tokens (family_id);
CREATE INDEX idx_refresh_tokens_expires ON refresh_tokens (expires_at);

-- Grantable permissions (e.g. an assistant allowed to manage equipment).
CREATE TABLE permissions (
  id           smallint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  code         text NOT NULL UNIQUE,
  description  text NOT NULL
);

CREATE TABLE user_permissions (
  user_id        uuid        NOT NULL REFERENCES users(id),
  permission_id  smallint    NOT NULL REFERENCES permissions(id),
  granted_by     uuid        NOT NULL REFERENCES users(id),
  granted_at     timestamptz NOT NULL DEFAULT now(),
  revoked_at     timestamptz,
  PRIMARY KEY (user_id, permission_id)
);

-- Short-lived QR identifiers: random token, no personal data inside.
CREATE TABLE user_qr_codes (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id     uuid        NOT NULL REFERENCES users(id),
  token_hash  text        NOT NULL UNIQUE,
  issued_at   timestamptz NOT NULL DEFAULT now(),
  expires_at  timestamptz NOT NULL,
  revoked_at  timestamptz
);
CREATE INDEX idx_user_qr_active ON user_qr_codes (user_id) WHERE revoked_at IS NULL;

CREATE TABLE device_tokens (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id      uuid        NOT NULL REFERENCES users(id),
  platform     text        NOT NULL CHECK (platform IN ('ANDROID','IOS')),
  fcm_token    text        NOT NULL UNIQUE,
  locale       text        NOT NULL DEFAULT 'ar' CHECK (locale IN ('ar','en')),
  last_seen_at timestamptz NOT NULL DEFAULT now(),
  revoked_at   timestamptz,
  created_at   timestamptz NOT NULL DEFAULT now(),
  updated_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_device_tokens_user ON device_tokens (user_id) WHERE revoked_at IS NULL;

-- In-app notification inbox (push is a copy of these).
CREATE TABLE notifications (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id  uuid        NOT NULL REFERENCES branches(id),
  user_id    uuid        NOT NULL REFERENCES users(id),
  type       text        NOT NULL,          -- APPROVAL_REQUEST, LEAVE_DECLINED, REMINDER ...
  title_key  text        NOT NULL,          -- localization key
  body_key   text        NOT NULL,
  params     jsonb       NOT NULL DEFAULT '{}'::jsonb,
  data       jsonb       NOT NULL DEFAULT '{}'::jsonb,   -- deep-link payload
  read_at    timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_notifications_user_created ON notifications (user_id, created_at DESC);
CREATE INDEX idx_notifications_unread       ON notifications (user_id) WHERE read_at IS NULL;

-- Idempotency for offline-first writes (client retries must not duplicate).
CREATE TABLE idempotency_keys (
  user_id          uuid        NOT NULL REFERENCES users(id),
  idem_key         text        NOT NULL,
  endpoint         text        NOT NULL,
  request_hash     text        NOT NULL,
  response_status  smallint,
  response_body    jsonb,
  created_at       timestamptz NOT NULL DEFAULT now(),
  expires_at       timestamptz NOT NULL,
  PRIMARY KEY (user_id, idem_key)
);
CREATE INDEX idx_idempotency_expires ON idempotency_keys (expires_at);

CREATE TABLE data_deletion_requests (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id       uuid        NOT NULL REFERENCES users(id),
  status        text        NOT NULL DEFAULT 'REQUESTED'
                CHECK (status IN ('REQUESTED','PROCESSING','COMPLETED','REJECTED')),
  requested_at  timestamptz NOT NULL DEFAULT now(),
  processed_by  uuid        REFERENCES users(id),
  processed_at  timestamptz,
  notes         text
);
CREATE INDEX idx_deletion_requests_status ON data_deletion_requests (status);

-- ---------- Seed lookups ----------
INSERT INTO specialties (code, name_en, name_ar) VALUES
  ('ORTHOPEDIC',      'Orthopedic',            'العظام'),
  ('NEUROLOGICAL',    'Neurological',          'الأعصاب'),
  ('SPORTS_INJURY',   'Sports injuries',       'إصابات الملاعب'),
  ('PEDIATRIC',       'Pediatric',             'الأطفال'),
  ('GERIATRIC',       'Geriatric',             'كبار السن'),
  ('CARDIOPULMONARY', 'Cardiopulmonary',       'القلب والصدر'),
  ('WOMENS_HEALTH',   'Women''s health',       'صحة المرأة'),
  ('POST_SURGICAL',   'Post-surgical',         'ما بعد الجراحة'),
  ('PAIN_MANAGEMENT', 'Pain management',       'إدارة الألم');

INSERT INTO permissions (code, description) VALUES
  ('EQUIPMENT_MANAGE',     'Add and edit equipment and its status'),
  ('PAYMENT_RECORD_CASH',  'Record cash payments'),
  ('APPOINTMENT_ASSIGN',   'Assign or reassign appointments to doctors'),
  ('PATIENT_CHECKIN',      'Scan patient QR and record arrival'),
  ('REPORTS_VIEW',         'View branch reports');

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
