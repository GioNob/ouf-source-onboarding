alter table ouf_onboarding.csv_comparison_renewal
  add column request_hash char(71), add column receipt text, add column decided_at timestamptz;

create table ouf_onboarding.csv_destination_selection (
  selection_ref uuid primary key,
  mandate_ref uuid not null,
  plan_id char(64) not null, selection_revision bigint not null check(selection_revision between 1 and 9007199254740991),
  tenant_id text not null, issuer text not null, subject_id text not null,
  command_key uuid not null, expires_at timestamptz not null,
  version bigint not null default 1, choice_key uuid, choice_hash char(71), destination text,
  unique(tenant_id,issuer,subject_id,command_key),
  unique(tenant_id,issuer,subject_id,plan_id,selection_revision),
  unique(tenant_id,issuer,subject_id,choice_key)
);
create table ouf_onboarding.csv_destination_option (
  selection_ref uuid references ouf_onboarding.csv_destination_selection on delete cascade,
  source_id text not null, option_id uuid not null,
  destination text, primary key(selection_ref,source_id), unique(selection_ref,option_id)
);

create table ouf_onboarding.csv_rename_decision (
  practice_id uuid, revision int, decision_ref uuid not null unique,
  tenant_id text not null, issuer text not null, subject_id text not null,
  command_key uuid not null, request_hash char(71) not null, evidence text not null,
  decided_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  unique(tenant_id,issuer,subject_id,command_key),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create trigger csv_rename_immutable before update or delete on ouf_onboarding.csv_rename_decision
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
