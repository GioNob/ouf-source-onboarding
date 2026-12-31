-- Provisioned by the owner after compatibility and vocabulary review. No default entries.
create table ouf_onboarding.csv_discovery_lexicon (
  tenant_id text not null,
  publication_set_id uuid not null,
  class_revision uuid not null,
  lexicon_version text not null check (lexicon_version ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
  manifest jsonb not null check (jsonb_typeof(manifest)='object' and octet_length(manifest::text)<=1048576),
  expires_at timestamptz not null check (isfinite(expires_at)),
  revoked boolean not null default false,
  primary key (tenant_id,publication_set_id,class_revision,lexicon_version)
);
-- A version is immutable. Revocation is one-way. Never fall back to an older version.
create function ouf_onboarding.csv_discovery_revoke_only() returns trigger language plpgsql as $$
begin
  if tg_op='UPDATE' and not old.revoked and new.revoked
     and (to_jsonb(old)-'revoked')=(to_jsonb(new)-'revoked') then return new; end if;
  raise exception 'DISCOVERY_LEXICON_IMMUTABLE';
end $$;
create trigger csv_discovery_revoke_only before update or delete on ouf_onboarding.csv_discovery_lexicon
  for each row execute function ouf_onboarding.csv_discovery_revoke_only();

create table ouf_onboarding.csv_discovery_scan (
  practice_id uuid not null references ouf_onboarding.csv_practice,
  ordinal integer not null check (ordinal between 0 and 511),
  scan_hash text not null check (scan_hash ~ '^sha256:[0-9a-f]{64}$'),
  completed integer not null check (completed>0),
  primary key (practice_id,ordinal,scan_hash)
);

create table ouf_onboarding.csv_discovery_eligibility (
  practice_id uuid not null references ouf_onboarding.csv_practice,
  ordinal integer not null check (ordinal between 0 and 511),
  generation integer not null check (generation>0),
  revision integer not null check (revision>0),
  challenge_id uuid not null references ouf_onboarding.csv_review(challenge_id),
  profile_hash text not null,
  policy_version text not null,
  lexicon_version text,
  lexicon_hash text,
  entry_id uuid,
  scan_hash text not null,
  decision_hash text not null,
  state text not null check (state in ('PENDING','DENIED_PERSONAL','DENIED_RESTRICTED','NEEDS_MEANING','ALLOWED')),
  reason text,
  operation_id uuid unique,
  evidence_hash text,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key (practice_id,ordinal,generation),
  check ((state='ALLOWED')=(operation_id is not null)),
  check ((state='ALLOWED')=(entry_id is not null)),
  check ((state='ALLOWED')=(evidence_hash is not null)),
  check ((state='ALLOWED')=(reason is null))
);
create table ouf_onboarding.csv_discovery_meaning_command (
  tenant_id text not null, issuer text not null, subject_id text not null,
  command_key uuid not null, request_hash text not null,
  challenge_id uuid not null references ouf_onboarding.csv_review(challenge_id),
  practice_id uuid not null, ordinal integer not null, generation integer not null,
  lexicon_version text not null, entry_id uuid not null,
  primary key (tenant_id,issuer,subject_id,command_key),
  unique (challenge_id,ordinal,lexicon_version),
  foreign key (practice_id,ordinal,generation)
    references ouf_onboarding.csv_discovery_eligibility(practice_id,ordinal,generation)
);
create trigger csv_discovery_history before update or delete on ouf_onboarding.csv_discovery_eligibility
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger csv_discovery_command_history before update or delete on ouf_onboarding.csv_discovery_meaning_command
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Only failed read dependencies have an open incident. The next authorized poll probes it.
create table ouf_onboarding.csv_discovery_wait (
  incident_id uuid primary key,
  tenant_id text not null,
  dependency text not null,
  opened_at timestamptz not null default clock_timestamp(),
  retry_at timestamptz not null,
  failures bigint not null check (failures>0),
  fence uuid,
  resolved_at timestamptz
);
create unique index csv_discovery_one_wait on ouf_onboarding.csv_discovery_wait(tenant_id,dependency)
  where resolved_at is null;
