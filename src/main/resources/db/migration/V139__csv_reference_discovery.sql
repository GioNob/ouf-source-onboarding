-- V138 remains the decision / adoption / outbox journal. No CSV cell is copied here.
-- A refused attempt is retained but did not consume a UDP version.
alter table ouf_onboarding.csv_reference_decision add column refused boolean not null default false;
create unique index csv_reference_effective_version on ouf_onboarding.csv_reference_decision(tenant_id,rule_id,version)
  where choice<>'NOT_A_REFERENCE' and not refused;
drop index ouf_onboarding.csv_reference_version;

create table ouf_onboarding.csv_reference_rule (
  tenant_id text not null, source_id text not null, role text not null, property text not null,
  rule_id uuid primary key, unique(tenant_id,source_id,role,property)
);

create table ouf_onboarding.csv_reference_dependency (
  tenant_id text not null, practice_id uuid not null references ouf_onboarding.csv_practice,
  rule_id uuid not null references ouf_onboarding.csv_reference_rule, revision integer not null,
  record_type text not null, property text not null, target_type text not null default '',
  generation bigint not null default 0, examined bigint not null default -1,
  primary key(practice_id,rule_id,target_type)
);
create index csv_reference_inverse on ouf_onboarding.csv_reference_dependency
  (tenant_id,record_type,property,target_type);
create index csv_reference_target on ouf_onboarding.csv_reference_dependency(tenant_id,target_type);

create table ouf_onboarding.csv_reference_wake (
  generation bigint generated always as identity primary key,
  tenant_id text not null, practice_id uuid, record_type text, column_offset int not null default 0,
  state text not null default 'READY' check(state in ('READY','BLOCKED')),
  created_at timestamptz not null default clock_timestamp()
);
-- Old publications and newly promoted practices use the same local queue.
insert into ouf_onboarding.csv_reference_wake(tenant_id,practice_id)
  select p.tenant_id,p.practice_id from ouf_onboarding.csv_practice p
    join ouf_onboarding.csv_execution x using(practice_id)
    join ouf_onboarding.published_configuration c on c.publication_id=x.publication_id
  where x.phase='VISIBLE' and c.active;

create table ouf_onboarding.csv_reference_option (
  option_id uuid primary key, practice_id uuid not null references ouf_onboarding.csv_practice,
  rule_id uuid not null references ouf_onboarding.csv_reference_rule,
  owner_hash text not null, card_version bigint not null, revision integer not null, configuration_hash text not null,
  fingerprint text not null, choice text not null, expires_at timestamptz not null,
  unique(practice_id,rule_id,owner_hash,fingerprint)
);
create index csv_reference_option_expiry on ouf_onboarding.csv_reference_option(expires_at);
create table ouf_onboarding.csv_reference_cursor (
  token uuid primary key, owner_hash text not null, practice_id uuid not null,
  projection text not null, question_offset int not null, option_offset int not null, expires_at timestamptz not null
);
create index csv_reference_cursor_expiry on ouf_onboarding.csv_reference_cursor(expires_at);

-- Private pages are usable only under a freshly authenticated snapshot.
create table ouf_onboarding.csv_reference_scan (
  scope text not null, position integer not null, page text not null, expires_at timestamptz not null,
  primary key(scope,position)
);
create index csv_reference_scan_expiry on ouf_onboarding.csv_reference_scan(expires_at);

create table ouf_onboarding.csv_reference_preparation (
  option_id uuid primary key references ouf_onboarding.csv_reference_option,
  tenant_id text not null, semantic_id text not null, command_key uuid not null,
  command_hash text not null, document text not null, version bigint not null default 0,
  intent_key uuid, intent_hash text, completed boolean not null default false,
  unique(tenant_id,command_key), unique(tenant_id,intent_key)
);
create unique index csv_reference_one_draft on ouf_onboarding.csv_reference_preparation(tenant_id,semantic_id)
  where not completed;

-- The lease and the retry state survive changes of browser, cursor and command key.
create table ouf_onboarding.csv_reference_work (
  practice_id uuid not null references ouf_onboarding.csv_practice, tenant_id text not null, source_id text not null,
  operation text not null, state text not null check(state in ('RUNNING','WAITING','BLOCKED','DONE')),
  attempts int not null default 0, began timestamptz not null default clock_timestamp(),
  due timestamptz, fence uuid, version bigint not null default 0, dependency text,
  primary key(practice_id,operation)
);
create index csv_reference_incidents on ouf_onboarding.csv_reference_work(tenant_id,dependency,state);
-- D-155. Preserve V138 counters and reconcile every suspended delivery before sending.
alter table ouf_onboarding.csv_reference_delivery
  drop constraint csv_reference_delivery_attempts_check,
  add constraint csv_reference_attempts_nonnegative check(attempts>=0);
update ouf_onboarding.csv_reference_delivery set due=clock_timestamp(),lookup_required=true,fence=null
  where state='WAITING' and due is null and incident_open;

-- Dependency impact counts, not an authority to merge individual causes or send notifications.
create view ouf_onboarding.csv_reference_dependency_impact as
select tenant_id,dependency,count(distinct practice_id) as affected_practices,count(*) as affected_operations,
       min(began) as since,bool_or(incident) as incident_open
from (
  select tenant_id,coalesce(dependency,'ONBOARDING') as dependency,practice_id,began,
         attempts>=128 or began<=clock_timestamp()-interval '24 hours' as incident
  from ouf_onboarding.csv_reference_work where state in ('WAITING','RUNNING') and dependency is not null
  union all
  select d.tenant_id,'UDP',d.practice_id,q.created_at,q.incident_open
  from ouf_onboarding.csv_reference_delivery q join ouf_onboarding.csv_reference_decision d using(decision_ref)
  where q.state='WAITING' and (q.incident_open or q.reason='REFERENCE_INSTALL_WAIT')
) impact group by tenant_id,dependency;
