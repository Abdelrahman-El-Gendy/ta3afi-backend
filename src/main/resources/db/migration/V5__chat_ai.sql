-- =====================================================================
-- V5: Internal chat (manager, doctors, assistants) and AI support tables.
-- Patients are not chat members. No medical data in chat: a patient may only be
-- referenced by id (patient_ref_id) and shown as a short label.
-- =====================================================================

CREATE TABLE chat_rooms (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id   uuid        NOT NULL REFERENCES branches(id),
  room_type   text        NOT NULL CHECK (room_type IN ('DIRECT','GROUP')),
  name        text,
  direct_key  text,                         -- "<smaller-user-id>:<larger-user-id>" prevents duplicate DMs
  created_by  uuid        NOT NULL REFERENCES users(id),
  created_at  timestamptz NOT NULL DEFAULT now(),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  deleted_at  timestamptz,
  CHECK (
    (room_type = 'DIRECT' AND direct_key IS NOT NULL AND name IS NULL) OR
    (room_type = 'GROUP'  AND direct_key IS NULL     AND name IS NOT NULL)
  )
);
CREATE UNIQUE INDEX uq_chat_direct_key ON chat_rooms (direct_key) WHERE direct_key IS NOT NULL;

CREATE TABLE chat_room_members (
  room_id       uuid        NOT NULL REFERENCES chat_rooms(id),
  user_id       uuid        NOT NULL REFERENCES users(id),
  member_role   text        NOT NULL DEFAULT 'MEMBER' CHECK (member_role IN ('MEMBER','ADMIN')),
  joined_at     timestamptz NOT NULL DEFAULT now(),
  left_at       timestamptz,
  last_read_at  timestamptz,
  PRIMARY KEY (room_id, user_id)
);
CREATE INDEX idx_chat_members_user ON chat_room_members (user_id) WHERE left_at IS NULL;

CREATE TABLE chat_messages (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  room_id            uuid        NOT NULL REFERENCES chat_rooms(id),
  sender_id          uuid        NOT NULL REFERENCES users(id),
  client_message_id  uuid        NOT NULL,        -- idempotency for offline send
  body               text        NOT NULL CHECK (length(body) BETWEEN 1 AND 4000),
  patient_ref_id     uuid        REFERENCES users(id),
  created_at         timestamptz NOT NULL DEFAULT now(),
  updated_at         timestamptz NOT NULL DEFAULT now(),
  edited_at          timestamptz,
  deleted_at         timestamptz,
  UNIQUE (room_id, sender_id, client_message_id)
);
CREATE INDEX idx_chat_messages_room_time ON chat_messages (room_id, created_at DESC);
CREATE INDEX idx_chat_messages_updated   ON chat_messages (updated_at);

-- Aggregated, anonymized statistics feeding the doctor's private skill-development insights.
-- Contains NO patient identifiers.
CREATE TABLE doctor_case_aggregates (
  id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id           uuid        NOT NULL REFERENCES branches(id),
  doctor_id           uuid        NOT NULL REFERENCES users(id),
  period_start        date        NOT NULL,
  period_end          date        NOT NULL,
  specialty_id        smallint    REFERENCES specialties(id),
  condition_category  text        NOT NULL DEFAULT 'GENERAL',
  cases_count         integer     NOT NULL CHECK (cases_count >= 0),
  avg_pain_reduction  numeric(5,2),
  avg_adherence_pct   numeric(5,2) CHECK (avg_adherence_pct BETWEEN 0 AND 100),
  avg_rating          numeric(3,2) CHECK (avg_rating BETWEEN 1 AND 5),
  computed_at         timestamptz NOT NULL DEFAULT now(),
  CHECK (period_end >= period_start),
  UNIQUE (doctor_id, period_start, period_end, specialty_id, condition_category)
);

-- PRIVATE to the doctor. No manager endpoint may read this table.
CREATE TABLE doctor_skill_insights (
  id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id        uuid        NOT NULL REFERENCES branches(id),
  doctor_id        uuid        NOT NULL REFERENCES users(id),
  summary          text,
  recommendations  jsonb       NOT NULL DEFAULT '[]'::jsonb,   -- courses/resources, not evaluations
  status           text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISMISSED')),
  dismissed_at     timestamptz,
  ai_provider      text,
  ai_model         text,
  generated_at     timestamptz NOT NULL DEFAULT now(),
  created_at       timestamptz NOT NULL DEFAULT now(),
  updated_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_skill_insights_doctor ON doctor_skill_insights (doctor_id, generated_at DESC);

-- Log of AI calls. Stores metadata only, never the content sent or received.
CREATE TABLE ai_request_logs (
  id                      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  branch_id               uuid        NOT NULL REFERENCES branches(id),
  requested_by            uuid        NOT NULL REFERENCES users(id),
  feature                 text        NOT NULL CHECK (feature IN ('DOCTOR_SUGGESTION','SKILL_DEVELOPMENT')),
  provider                text        NOT NULL,
  model                   text,
  anonymized_input_hash   text,
  latency_ms              integer,
  status                  text        NOT NULL CHECK (status IN ('OK','ERROR','BLOCKED')),
  error_code              text,
  created_at              timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_ai_logs_user_time ON ai_request_logs (requested_by, created_at DESC);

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
