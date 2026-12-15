-- Predecessor V63. Additive only. V62 supplies the immutable control identity,
-- V52 the append-only trigger. No backfill from INSTALL receipts.
create table ouf_onboarding.row_periodic_owner_proof (
  grant_hash text not null check (grant_hash ~ '^sha256:[0-9a-f]{64}$'),
  producer text not null check (producer in ('ONBOARDING','AUTHORIZATION')),
  request_hash text not null, binding_hash text not null,
  control_id uuid not null references ouf_onboarding.row_control_event(event_id),
  control_version bigint not null check (control_version>0),
  proof text not null, proof_hash text not null, base_proof text not null,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(grant_hash,producer),
  unique(request_hash,producer)
);
create trigger row_periodic_owner_immutable before update or delete on ouf_onboarding.row_periodic_owner_proof
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
