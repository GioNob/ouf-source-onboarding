-- After V64. V52 immutable trigger, V53 cadence. No changes to predecessor writes.
create table ouf_onboarding.row_periodic_preflight (
  publication_id uuid primary key references ouf_onboarding.api_conversation_cadence(publication_id),
  tenant_id text not null, source_id text not null, scope_hash text not null unique,
  binding_hash text not null, candidate text not null, facts text not null,
  preflight_hash text not null unique, created_at timestamptz not null default clock_timestamp()
);
create table ouf_onboarding.row_periodic_ack (
  preflight_hash text primary key references ouf_onboarding.row_periodic_preflight(preflight_hash),
  acknowledged_at timestamptz not null default clock_timestamp()
);

-- Keep a reservation even across timeouts. Neither a reservation nor an ACK is a command.
create table ouf_onboarding.row_periodic_slot (
  publication_id uuid not null references ouf_onboarding.row_periodic_preflight(publication_id),
  tenant_id text not null, source_id text not null, due_at timestamptz not null,
  scope_hash text not null, partition_hash text not null,
  generation bigint not null check (generation>0), sequence_no bigint not null check (sequence_no>0),
  lot_id uuid not null, run_id uuid not null, request_hash text primary key, request_body text not null,
  skipped bigint not null check (skipped>=0), reserved_at timestamptz not null default clock_timestamp(),
  unique (tenant_id,source_id,publication_id,due_at),
  unique (partition_hash,sequence_no), unique (partition_hash,lot_id),
  unique (tenant_id,source_id,run_id), unique (scope_hash,generation)
);
create table ouf_onboarding.row_periodic_projection (
  request_hash text primary key references ouf_onboarding.row_periodic_slot(request_hash),
  grant_hash text not null unique, pair text not null,
  issued_at timestamptz not null default clock_timestamp()
);

-- The pointer is derived from committed pairs only. No mutable pointer to rewind.
create view ouf_onboarding.row_periodic_current as
  select distinct on (s.scope_hash) s.*,p.grant_hash,p.pair
  from ouf_onboarding.row_periodic_slot s join ouf_onboarding.row_periodic_projection p using(request_hash)
  order by s.scope_hash,s.generation desc;

create trigger row_preflight_immutable before update or delete on ouf_onboarding.row_periodic_preflight
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger row_preflight_ack_immutable before update or delete on ouf_onboarding.row_periodic_ack
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger row_slot_immutable before update or delete on ouf_onboarding.row_periodic_slot
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger row_projection_immutable before update or delete on ouf_onboarding.row_periodic_projection
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
