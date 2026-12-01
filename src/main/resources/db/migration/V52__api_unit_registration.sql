-- Source API owner (ouf.source-api.v1 §3.2, task-61j). Additive only (D-080):
-- the predecessor neither reads nor writes these tables.

-- One immutable schema snapshot per prepare, READY or REJECTED. profile_version grows per pair.
CREATE TABLE ouf_onboarding.api_unit_snapshot (
  profile_id uuid PRIMARY KEY,
  tenant_id text NOT NULL CHECK (btrim(tenant_id) <> '' AND length(tenant_id) <= 256),
  binding_ref text NOT NULL CHECK (binding_ref ~ '^gateway://sources/[a-z0-9][a-z0-9-]{0,62}$'),
  collection text NOT NULL CHECK (collection ~ '^[a-z][a-z0-9_-]{0,62}$'),
  source_id varchar(160) NOT NULL CHECK (source_id ~ '^[a-z0-9][a-z0-9-]{0,159}$'),
  profile_version integer NOT NULL CHECK (profile_version > 0),
  prepared_by text NOT NULL CHECK (btrim(prepared_by) <> ''),
  schema_version text NOT NULL,
  fields_sha256 char(64) NOT NULL,
  epoch text,
  source_schema jsonb NOT NULL,
  unit_profile jsonb NOT NULL,
  schema_hash char(71) NOT NULL,
  extraction jsonb NOT NULL,
  readiness jsonb NOT NULL,
  status text NOT NULL CHECK (status IN ('READY','REJECTED')),
  created_at timestamptz NOT NULL DEFAULT transaction_timestamp(),
  UNIQUE (tenant_id, binding_ref, collection, profile_version)
);

-- The pair (bindingRef, collection) binds one source in the tenant (D-093 point 1).
-- Only a READY prepare writes it; a rejected prepare never reserves the pair.
CREATE TABLE ouf_onboarding.api_unit_registration (
  tenant_id text NOT NULL,
  binding_ref text NOT NULL,
  collection text NOT NULL,
  source_id varchar(160) NOT NULL UNIQUE REFERENCES ouf_onboarding.source(source_id),
  registered_by text NOT NULL CHECK (btrim(registered_by) <> ''),
  first_profile_id uuid NOT NULL REFERENCES ouf_onboarding.api_unit_snapshot(profile_id),
  created_at timestamptz NOT NULL DEFAULT transaction_timestamp(),
  PRIMARY KEY (tenant_id, binding_ref, collection)
);

-- Idempotency of source.api.prepare per authenticated tenant and subject (D-085 point 4).
CREATE TABLE ouf_onboarding.api_prepare_command (
  tenant_id text NOT NULL,
  subject_id text NOT NULL,
  command_key uuid NOT NULL,
  request_hash char(71) NOT NULL,
  profile_id uuid NOT NULL REFERENCES ouf_onboarding.api_unit_snapshot(profile_id),
  created_at timestamptz NOT NULL DEFAULT transaction_timestamp(),
  PRIMARY KEY (tenant_id, subject_id, command_key)
);

CREATE FUNCTION ouf_onboarding.reject_api_unit_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'ONB_API_UNIT_IMMUTABLE' USING ERRCODE = 'integrity_constraint_violation';
END $$;
CREATE TRIGGER api_unit_snapshot_immutable BEFORE UPDATE OR DELETE ON ouf_onboarding.api_unit_snapshot
  FOR EACH ROW EXECUTE FUNCTION ouf_onboarding.reject_api_unit_mutation();
CREATE TRIGGER api_unit_registration_immutable BEFORE UPDATE OR DELETE ON ouf_onboarding.api_unit_registration
  FOR EACH ROW EXECUTE FUNCTION ouf_onboarding.reject_api_unit_mutation();
CREATE TRIGGER api_prepare_command_immutable BEFORE UPDATE OR DELETE ON ouf_onboarding.api_prepare_command
  FOR EACH ROW EXECUTE FUNCTION ouf_onboarding.reject_api_unit_mutation();

CREATE TABLE ouf_onboarding.api_draft_command (
  tenant_id text NOT NULL,
  subject_id text NOT NULL,
  command_key text NOT NULL,
  request_hash char(71) NOT NULL,
  version_id uuid NOT NULL UNIQUE REFERENCES ouf_onboarding.onboarding_version(onboarding_version_id),
  expected_publication_version uuid REFERENCES ouf_onboarding.onboarding_version(onboarding_version_id),
  PRIMARY KEY (tenant_id,subject_id,command_key)
);

-- One finite, fenced read-recovery budget per dependency resource, across commands and restarts.
CREATE TABLE ouf_onboarding.api_fetch_recovery (
  tenant_id text NOT NULL, binding_ref text NOT NULL, resource_key text NOT NULL,
  deadline timestamptz NOT NULL, retry_at timestamptz NOT NULL,
  incident_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE,
  generation bigint NOT NULL DEFAULT 1, started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  maximum_attempts integer NOT NULL DEFAULT 128, maximum_seconds integer NOT NULL DEFAULT 86400,
  attempts integer NOT NULL DEFAULT 0, fence uuid, last_code text,
  paused boolean NOT NULL DEFAULT false, actor text, reason text, decision_ref uuid,
  PRIMARY KEY (tenant_id,binding_ref,resource_key)
);

-- One incident across exhausted budgets. A successful fenced read closes it and retains the sessions.
CREATE TABLE ouf_onboarding.api_fetch_incident (
  incident_id uuid PRIMARY KEY, tenant_id text NOT NULL, binding_ref text NOT NULL, resource_key text NOT NULL,
  opened_at timestamptz NOT NULL DEFAULT clock_timestamp(), resolved_at timestamptz
);
CREATE UNIQUE INDEX api_fetch_open_incident ON ouf_onboarding.api_fetch_incident(tenant_id,binding_ref,resource_key)
  WHERE resolved_at IS NULL;
CREATE TABLE ouf_onboarding.api_fetch_session (
  incident_id uuid NOT NULL REFERENCES ouf_onboarding.api_fetch_incident, generation bigint NOT NULL,
  started_at timestamptz NOT NULL, deadline timestamptz NOT NULL, maximum_attempts integer NOT NULL,
  maximum_seconds integer NOT NULL, attempts integer NOT NULL, actor text, reason text, decision_ref uuid,
  outcome text NOT NULL, PRIMARY KEY(incident_id,generation)
);

-- Reserve the logical command, never the collection, before the first dependency read.
CREATE TABLE ouf_onboarding.api_prepare_intent (
  tenant_id text NOT NULL, subject_id text NOT NULL, command_key uuid NOT NULL,
  source_id varchar(160) NOT NULL, request_hash char(71) NOT NULL,
  error_code text, error_status integer, error_properties jsonb, resumable boolean NOT NULL DEFAULT false,
  PRIMARY KEY (tenant_id,subject_id,command_key),
  CHECK ((error_code IS NULL) = (error_status IS NULL))
);
