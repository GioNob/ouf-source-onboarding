-- One serial journal per dataset. The peer owns both revision and state hash.
create table ouf_onboarding.csv_visibility (
  tenant_id text not null, source_id text not null references ouf_onboarding.source(source_id),
  primary key (tenant_id,source_id),
  journal jsonb not null default '{}',
  checked_at timestamptz, due_at timestamptz default clock_timestamp(),
  first_at timestamptz, attempts integer not null default 0,
  fence uuid, blocked text, route_hash text, epoch timestamptz
);
create index csv_visibility_due on ouf_onboarding.csv_visibility(due_at) where blocked is null;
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
  tenant_id text not null, source_id text not null, actor text not null,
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
  actor text, reason text, epoch timestamptz, udp_withdrawn boolean not null default false,
  due_at timestamptz default clock_timestamp(), attempts integer not null default 0,
  first_at timestamptz, fence uuid, blocked text
);
create table ouf_onboarding.csv_visibility_import (
  tenant_id text not null, epoch timestamptz not null, digest text not null,
  primary key(tenant_id, epoch)
);

-- One durable stop per owner scope. No event bodies, column names or operator information in diagnostics.
create view ouf_onboarding.csv_visibility_pauses as
select tenant_id, source_id, 'VISIBILITY' as operation, null::uuid as withdrawal,
       first_at, attempts, due_at, blocked
from ouf_onboarding.csv_visibility
where blocked is not null or first_at is not null
union all
select w.tenant_id, w.source_id, 'WITHDRAW', w.event_id, k.first_at, k.attempts, k.due_at, k.blocked
from ouf_onboarding.csv_withdrawal_check k
join ouf_onboarding.row_mapping_withdrawal_outbox w using(event_id)
where k.blocked is not null or k.first_at is not null;
