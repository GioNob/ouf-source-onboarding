-- V65 reservations remain immutable. Only a pending request can be rejected or validated.
create table ouf_onboarding.row_periodic_attempt (
  publication_id uuid not null references ouf_onboarding.row_periodic_preflight(publication_id),
  tenant_id text not null, source_id text not null, due_at timestamptz not null,
  scope_hash text not null, partition_hash text not null,
  generation bigint not null check (generation>0), sequence_no bigint not null check (sequence_no>0),
  lot_id uuid not null, run_id uuid not null, request_hash text primary key, request_body text not null,
  skipped bigint not null check (skipped>=0), reserved_at timestamptz not null default clock_timestamp(),
  state text not null default 'PENDING' check (state in ('PENDING','VALIDATED','HEAD_CONFLICT','HEAD_DENIED')),
  unique (partition_hash,lot_id)
);
create unique index row_attempt_generation on ouf_onboarding.row_periodic_attempt(scope_hash,generation)
  where state in ('PENDING','VALIDATED');
create unique index row_attempt_due on ouf_onboarding.row_periodic_attempt(tenant_id,source_id,publication_id,due_at)
  where state in ('PENDING','VALIDATED');
create unique index row_attempt_sequence on ouf_onboarding.row_periodic_attempt(partition_hash,sequence_no)
  where state in ('PENDING','VALIDATED');
create unique index row_attempt_run on ouf_onboarding.row_periodic_attempt(tenant_id,source_id,run_id)
  where state in ('PENDING','VALIDATED');

-- Do not infer rejection or release any pre-existing V65 identity during upgrade.
insert into ouf_onboarding.row_periodic_attempt
  (publication_id,tenant_id,source_id,due_at,scope_hash,partition_hash,generation,sequence_no,
   lot_id,run_id,request_hash,request_body,skipped,reserved_at,state)
select publication_id,tenant_id,source_id,due_at,scope_hash,partition_hash,generation,sequence_no,
       lot_id,run_id,request_hash,request_body,skipped,reserved_at,'VALIDATED'
from ouf_onboarding.row_periodic_slot;
