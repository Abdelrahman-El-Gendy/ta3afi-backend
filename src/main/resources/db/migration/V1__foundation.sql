-- =====================================================================
-- V1: Foundation
-- Branches, audit infrastructure, ShedLock, shared helpers.
-- Conventions (apply to every migration):
--   * UUID primary keys (gen_random_uuid), timestamptz in UTC
--   * Enums are text + CHECK (easier to evolve than native ENUM types)
--   * Aggregate roots carry branch_id; child rows inherit it via their parent
--   * created_by / updated_at on mutable tables; deleted_at for soft delete
-- =====================================================================

CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE OR REPLACE FUNCTION set_updated_at() RETURNS trigger AS $$
BEGIN
  NEW.updated_at = now();
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TABLE branches (
  id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  name        text        NOT NULL,
  address     text,
  phone       text,
  timezone    text        NOT NULL DEFAULT 'Africa/Cairo',
  currency    char(3)     NOT NULL DEFAULT 'EGP',
  created_at  timestamptz NOT NULL DEFAULT now(),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  created_by  uuid,
  deleted_at  timestamptz
);

-- Who did what. Append-only (enforced by trigger below).
-- actor_user_id has no FK on purpose: the log must survive any user change.
CREATE TABLE audit_log (
  id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  branch_id      uuid REFERENCES branches(id),
  actor_user_id  uuid,
  action         text        NOT NULL,   -- e.g. USER_APPROVED, SETTINGS_CHANGED, PERMISSION_GRANTED
  entity_type    text        NOT NULL,
  entity_id      text,
  details        jsonb       NOT NULL DEFAULT '{}'::jsonb,   -- before/after, never secrets
  ip_address     inet,
  occurred_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_log_entity   ON audit_log (entity_type, entity_id, occurred_at DESC);
CREATE INDEX idx_audit_log_actor    ON audit_log (actor_user_id, occurred_at DESC);
CREATE INDEX idx_audit_log_branch   ON audit_log (branch_id, occurred_at DESC);

-- Every read of a patient's medical data is recorded here (AOP aspect).
CREATE TABLE sensitive_access_log (
  id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  branch_id      uuid REFERENCES branches(id),
  actor_user_id  uuid        NOT NULL,
  patient_id     uuid        NOT NULL,
  resource_type  text        NOT NULL,   -- HEALTH_PROFILE, SESSION_NOTES, TREATMENT_PLAN ...
  resource_id    text,
  accessed_at    timestamptz NOT NULL DEFAULT now(),
  ip_address     inet
);
CREATE INDEX idx_sensitive_access_patient ON sensitive_access_log (patient_id, accessed_at DESC);
CREATE INDEX idx_sensitive_access_actor   ON sensitive_access_log (actor_user_id, accessed_at DESC);

CREATE FUNCTION prevent_log_mutation() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_log_append_only
  BEFORE UPDATE OR DELETE ON audit_log
  FOR EACH ROW EXECUTE FUNCTION prevent_log_mutation();

CREATE TRIGGER trg_sensitive_access_append_only
  BEFORE UPDATE OR DELETE ON sensitive_access_log
  FOR EACH ROW EXECUTE FUNCTION prevent_log_mutation();

-- ShedLock (standard schema) so scheduled jobs never run twice.
CREATE TABLE shedlock (
  name        varchar(64)  PRIMARY KEY,
  lock_until  timestamptz  NOT NULL,
  locked_at   timestamptz  NOT NULL,
  locked_by   varchar(255) NOT NULL
);

-- Attach set_updated_at() to every table that has an updated_at column.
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
