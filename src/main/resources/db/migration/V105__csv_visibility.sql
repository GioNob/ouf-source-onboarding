-- One serial journal per dataset. The peer owns both revision and state hash.
create table ouf_onboarding.csv_visibility (
  tenant_id text not null, source_id text not null references ouf_onboarding.source(source_id),
  primary key (tenant_id,source_id),
  journal jsonb not null default '{}',
  checked_at timestamptz, due_at timestamptz default clock_timestamp(),
  first_at timestamptz, attempts integer not null default 0,
  fence uuid, waiting text, epoch timestamptz
);
create index csv_visibility_due on ouf_onboarding.csv_visibility(due_at);
create table ouf_onboarding.csv_visibility_receipt (
  event_id uuid primary key, tenant_id text not null, source_id text not null,
  body jsonb not null, receipt jsonb not null, received_at timestamptz not null default clock_timestamp(),
  foreign key(tenant_id,source_id) references ouf_onboarding.csv_visibility
);
create trigger csv_visibility_receipt_immutable before update or delete on ouf_onboarding.csv_visibility_receipt
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create table ouf_onboarding.csv_visibility_command (
  tenant_id text not null, issuer text not null, subject_id text not null,
  command_id uuid not null, digest text not null, response jsonb,
  primary key(tenant_id,issuer,subject_id,command_id),
  practice_id uuid not null, card_id uuid, intent text
);
create index csv_visibility_decisions on ouf_onboarding.csv_visibility_command(practice_id,card_id);
create table ouf_onboarding.csv_visibility_history (
  id bigint generated always as identity primary key,
  tenant_id text not null, source_id text not null, actor text not null, actor_name text,
  recorded_at timestamptz not null default clock_timestamp(),
  kind text not null, before_state jsonb, after_state jsonb, request_id uuid,
  foreign key(tenant_id,source_id) references ouf_onboarding.csv_visibility
);
create index csv_visibility_changes on ouf_onboarding.csv_visibility_history(tenant_id,source_id,id);
create trigger csv_visibility_history_immutable before update or delete on ouf_onboarding.csv_visibility_history
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Sidecar of the immutable outbox. The withdrawal task supplies the human attribution.
create table ouf_onboarding.csv_withdrawal_check (
  event_id uuid primary key references ouf_onboarding.row_mapping_withdrawal_outbox,
  actor text, actor_name text, reason text, epoch timestamptz, udp_withdrawn boolean not null default false,
  due_at timestamptz default clock_timestamp(), attempts integer not null default 0,
  first_at timestamptz, fence uuid, waiting text
);
create table ouf_onboarding.csv_visibility_import (
  tenant_id text not null, epoch timestamptz not null, digest text not null,
  primary key(tenant_id, epoch)
);

-- Work still to be settled. A delivery never stops: waits grow up to 15 minutes and nobody has to repair a row.
-- alert is only a signal, for refusals (every waiting reason except SERVICE and DATABASE) and after 128 attempts or 24 hours.
-- It ends by itself with the receipt. No event bodies, column names or operator information in diagnostics.
create view ouf_onboarding.csv_visibility_pauses as
select w.*, w.waiting is not null and w.waiting not in ('SERVICE','DATABASE')
         or w.attempts>=128 or w.first_at+interval '24 hours'<=clock_timestamp() as alert
from (
  select v.tenant_id, v.source_id, 'VISIBILITY' as operation, null::uuid as withdrawal, v.first_at, v.attempts, v.due_at, v.waiting
  from ouf_onboarding.csv_visibility v
  join ouf_onboarding.source s on s.source_id=v.source_id and s.status<>'DISABLED' -- Nothing to settle after a withdrawal.
  union all
  select o.tenant_id, o.source_id, 'WITHDRAW', o.event_id, k.first_at, k.attempts, k.due_at, k.waiting
  from ouf_onboarding.csv_withdrawal_check k
  join ouf_onboarding.row_mapping_withdrawal_outbox o using(event_id)
) w
where w.first_at is not null;
