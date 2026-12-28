-- Private preparation only. No change to source ownership, publication or draft transitions.
create table ouf_onboarding.csv_comparison (
  practice_id uuid references ouf_onboarding.csv_practice,
  revision int check (revision>0),
  tenant_id text not null,
  source_id text not null,
  opening text not null, -- includes the immutable identity plan, base and continuity proof
  opening_hash char(71) not null,
  group_count int not null check(group_count between 1 and 1000000),
  groups_hash char(71) not null,
  row_counts text not null,
  checkpoint text not null,
  version bigint not null default 0,
  due_at timestamptz,
  fence uuid,
  lease_until timestamptz,
  primary key(practice_id,revision),
  check ((fence is null)=(lease_until is null))
);
create index csv_comparison_due on ouf_onboarding.csv_comparison(due_at,practice_id,revision)
  where due_at is not null;
create index csv_comparison_busy on ouf_onboarding.csv_comparison(tenant_id,source_id,lease_until)
  where fence is not null;

-- Group payloads contain private identity components. Never project these into audit or status.
create table ouf_onboarding.csv_comparison_group (
  practice_id uuid, revision int, group_no int check(group_no between 1 and 1000000),
  items_hash char(71) not null,
  body text not null,
  received boolean not null default false,
  primary key(practice_id,revision,group_no),
  foreign key(practice_id,revision) references ouf_onboarding.csv_comparison
);
create index csv_comparison_missing on ouf_onboarding.csv_comparison_group(practice_id,revision,group_no)
  where not received;

create table ouf_onboarding.csv_comparison_renewal (
  practice_id uuid, revision int, session_no int check(session_no>0),
  actor text not null, reason text not null, decision_ref text not null unique,
  previous_budget text not null, new_budget text not null,
  primary key(practice_id,revision,session_no),
  foreign key(practice_id,revision) references ouf_onboarding.csv_comparison
);
