-- Additive after V64, before the V65 projection. V52 supplies the immutable trigger.
-- An opaque refusal invalidates just this authenticated U query, even before first publication.
create table ouf_onboarding.row_periodic_veto (
  tenant_id text not null, source_id text not null,
  scope_hash text not null check (scope_hash ~ '^[0-9a-f]{64}$'),
  producer text not null check (producer in ('ONBOARDING','AUTHORIZATION')),
  operation text not null check (operation in ('INSTALLED','HEAD')),
  query_hash text not null check (query_hash ~ '^sha256:[0-9a-f]{64}$'),
  generation bigint generated always as identity,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key (tenant_id,source_id,scope_hash,producer,operation,query_hash)
);
create trigger row_periodic_veto_immutable before update or delete on ouf_onboarding.row_periodic_veto
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
