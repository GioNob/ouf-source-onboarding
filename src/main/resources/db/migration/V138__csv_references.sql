-- Local selectors only. Semantic owns definitions. No examples or bearer tokens in this journal.
create table ouf_onboarding.csv_reference_template (
  tenant_id text not null, template_id uuid not null, spec jsonb not null,
  question varchar(512) check (length(trim(question))>0),
  primary key (tenant_id,template_id), check (jsonb_typeof(spec)='object')
);
create table ouf_onboarding.csv_reference_preview (
  practice_id uuid not null references ouf_onboarding.csv_practice(practice_id),
  rule_id uuid not null, card_version bigint not null, binding text not null,
  preview_hash text not null, expires_at timestamptz not null,
  primary key (practice_id,rule_id)
);
create table ouf_onboarding.csv_reference_decision (
  sequence_no bigint generated always as identity primary key,
  tenant_id text not null, source_id text not null, rule_id uuid not null,
  practice_id uuid not null references ouf_onboarding.csv_practice(practice_id),
  command_key uuid not null, command_hash text not null, decision_ref uuid not null unique,
  choice text not null check (choice in ('CONFIRM','NOT_A_REFERENCE','REVOKE')),
  actor text not null, client_id text not null, binding text not null,
  compatibility_hash text not null, model_hash text not null, template_hash text not null,
  preview_hash text not null, evidence_hash text not null, version bigint not null,
  action text not null default 'LOT_REFERENCE_BINDING' check(action='LOT_REFERENCE_BINDING'),
  capability text not null default 'ouf.onboarding.configuration.write' check(capability='ouf.onboarding.configuration.write'),
  decided_at timestamptz not null default clock_timestamp(), needs_review boolean not null default false,
  unique (tenant_id,command_key)
);
create index csv_reference_head on ouf_onboarding.csv_reference_decision(tenant_id,source_id,rule_id,sequence_no desc);
create unique index csv_reference_version on ouf_onboarding.csv_reference_decision(tenant_id,rule_id,version)
  where choice<>'NOT_A_REFERENCE';
create table ouf_onboarding.csv_reference_adoption (
  practice_id uuid not null references ouf_onboarding.csv_practice(practice_id),
  revision integer not null, rule_id uuid not null,
  decision_ref uuid not null references ouf_onboarding.csv_reference_decision(decision_ref),
  primary key(practice_id,revision,rule_id)
);
create table ouf_onboarding.csv_reference_delivery (
  event_id uuid primary key, decision_ref uuid not null unique references ouf_onboarding.csv_reference_decision(decision_ref),
  body text not null, body_hash text not null, receipt text,
  state text not null default 'DELIVERY_PENDING' check(state in ('DELIVERY_PENDING','WAITING','DELIVERED','NEEDS_REVIEW')),
  created_at timestamptz not null default clock_timestamp(), due timestamptz default clock_timestamp(),
  attempts integer not null default 0 check(attempts between 0 and 128),
  lookup_required boolean not null default false, fence uuid, reason text,
  incident_open boolean not null default false,
  check((state='DELIVERED')=(receipt is not null))
);
create index csv_reference_due on ouf_onboarding.csv_reference_delivery(due,event_id) where due is not null;

create table ouf_onboarding.csv_reference_seen (
  owner_hash text not null, list_id uuid not null, page integer not null, group_id uuid not null,
  selector text not null, expires_at timestamptz not null,
  primary key(owner_hash,list_id,page,group_id)
);
create index csv_reference_expiry on ouf_onboarding.csv_reference_seen(expires_at);
