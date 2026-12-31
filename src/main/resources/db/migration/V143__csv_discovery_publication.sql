-- The first verified receipt fixes the UTC version date for this publication.
-- The review expiry is always enforced separately, even for an unchanged publication.
create table ouf_onboarding.csv_discovery_publication (
  tenant_id text not null,
  publication_set_id uuid not null,
  catalog_hash text not null check (catalog_hash ~ '^sha256:[0-9a-f]{64}$'),
  lexicon_version date not null,
  revoked boolean not null default false,
  primary key (tenant_id,publication_set_id)
);
create trigger csv_discovery_publication_revoke_only before update or delete on ouf_onboarding.csv_discovery_publication
  for each row execute function ouf_onboarding.csv_discovery_revoke_only();

-- Additional bilingual labels from the same immutable Registry projection.
alter table ouf_onboarding.csv_meaning_metadata
  add column discovery_labels jsonb not null default '[]' check (jsonb_typeof(discovery_labels)='array');

-- Only the policy inputs of a successful delegated read. No token, receipt, file or query text.
create table ouf_onboarding.csv_discovery_access (
  operation_id uuid primary key references ouf_onboarding.csv_discovery_eligibility(operation_id),
  workload text not null,
  audience text not null,
  acr text not null,
  roles jsonb not null check (jsonb_typeof(roles)='array')
);
create trigger csv_discovery_access_history before update or delete on ouf_onboarding.csv_discovery_access
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Restored grants cannot resurrect an already refused generation.
create table ouf_onboarding.csv_discovery_end (
  operation_id uuid primary key references ouf_onboarding.csv_discovery_access,
  state text not null check (state in ('REVOKED','STALE')),
  recorded_at timestamptz not null default clock_timestamp()
);
create trigger csv_discovery_end_history before update or delete on ouf_onboarding.csv_discovery_end
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
