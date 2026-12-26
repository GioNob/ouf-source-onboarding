-- One peer state and one fenced delivery per dataset. Preview cell values never enter this journal.
create table ouf_onboarding.csv_open_data (
  tenant_id text not null, source_id text not null references ouf_onboarding.source(source_id),
  primary key(tenant_id,source_id), journal jsonb not null default '{}',
  checked_at timestamptz, last_read timestamptz, due_at timestamptz default clock_timestamp(), fence uuid,
  -- Derived on every journal write, including import. A STOP may first need a base from UDP.
  phase text generated always as (case
    when journal->>'stop' is not null then 'STOP_BASE'
    when journal->'flight'->>'action' is not null then journal->'flight'->>'action'
    when journal->>'prepared'='true' and journal->'state'->'draft'->>'status'='COMPUTING' then 'COMPUTING'
    else 'READ' end) stored,
  attempts bigint not null default 0, first_at timestamptz, waiting text, blocked boolean not null default false
);
create index csv_open_data_due on ouf_onboarding.csv_open_data(tenant_id,due_at) where not blocked;

create table ouf_onboarding.csv_open_data_history (
  id bigint generated always as identity primary key,
  tenant_id text not null, source_id text not null, practice_id uuid not null,
  actor text not null, kind text not null, recorded_at timestamptz not null default clock_timestamp(),
  decision_id uuid, digest text, event jsonb, receipt jsonb, review_office text,
  foreign key(tenant_id,source_id) references ouf_onboarding.csv_open_data
);
create unique index csv_open_data_commands on ouf_onboarding.csv_open_data_history(tenant_id,decision_id)
  where digest is not null;
create unique index csv_open_data_delayed on ouf_onboarding.csv_open_data_history(tenant_id,source_id,decision_id)
  where kind='STOP_DELAYED';
create index csv_open_data_changes on ouf_onboarding.csv_open_data_history(tenant_id,source_id,id);
create trigger csv_open_data_history_immutable before update or delete on ouf_onboarding.csv_open_data_history
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- A version check cannot get a new outage budget from a new work id.
create table ouf_onboarding.csv_open_data_family_wait (
  tenant_id text not null, source_id text not null references ouf_onboarding.source(source_id),
  first_at timestamptz not null default clock_timestamp(), attempts integer not null,
  due_at timestamptz, fence uuid, blocked boolean not null default false, reason text,
  primary key (tenant_id,source_id)
);

-- A single current issue per publication. No row ids, cell values or catalog text.
create view ouf_onboarding.csv_open_data_attention as
select tenant_id,source_id,phase,first_at,attempts,waiting,blocked,
       (blocked or first_at+interval '24 hours'<=clock_timestamp()) as alert,
       journal->'state'->'waiting' as impact
from ouf_onboarding.csv_open_data
where blocked or waiting is not null or first_at+interval '24 hours'<=clock_timestamp() or journal->'state'->'waiting'->>'code' is not null;

-- Latest unresolved catalog question, one entry per source, without form text.
create view ouf_onboarding.csv_open_data_office_review as
select tenant_id,source_id,review_office,recorded_at,decision_id from (
  select distinct on (tenant_id,source_id) tenant_id,source_id,review_office,recorded_at,decision_id
  from ouf_onboarding.csv_open_data_history where kind in ('PREPARE','STOP','REJECT','STOP_DONE')
  order by tenant_id,source_id,id desc
) latest where review_office is not null;
