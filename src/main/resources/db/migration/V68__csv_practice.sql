-- The native draft remains non-executable. Its lock_version fences the
-- append-only workflow, including changes requested on the same practice.
create table ouf_onboarding.csv_practice (
  practice_id uuid primary key references ouf_onboarding.onboarding_version,
  tenant_id text not null, issuer text not null, subject_id text not null,
  source_id text not null unique references ouf_onboarding.source,
  asset_id uuid not null unique references ouf_onboarding.managed_file_asset,
  profile_id uuid not null unique references ouf_onboarding.file_profile,
  staging_ref text not null, source_document text not null, policy_hash char(71) not null,
  command_key uuid not null, request_hash char(71) not null,
  unique(tenant_id,issuer,subject_id,command_key)
);
create table ouf_onboarding.csv_pin (
  practice_id uuid references ouf_onboarding.csv_practice,
  version int check(version>0), document text not null,
  primary key(practice_id,version)
);
create table ouf_onboarding.csv_revision (
  practice_id uuid references ouf_onboarding.row_csv_binding,
  revision int check(revision>0), expected_version int not null, pin_version int not null,
  tenant_id text not null, issuer text not null, subject_id text not null, command_key uuid not null,
  request_hash char(71) not null, basis text not null, evidence_hash char(71) not null,
  primary key(practice_id,revision), unique(practice_id,expected_version),
  unique(tenant_id,issuer,subject_id,command_key),
  foreign key(practice_id,pin_version) references ouf_onboarding.csv_pin
);
create table ouf_onboarding.csv_reconcile (
  practice_id uuid, revision int, recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create trigger csv_reconcile_immutable before update or delete on ouf_onboarding.csv_reconcile
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create table ouf_onboarding.csv_page (
  practice_id uuid, revision int, end_offset int check(end_offset>0),
  primary key(practice_id,revision,end_offset),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create trigger csv_page_immutable before update or delete on ouf_onboarding.csv_page
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create table ouf_onboarding.csv_receipt (
  practice_id uuid, revision int, receipt_id uuid not null unique, callback_hash char(71) not null,
  model text not null, manifest text not null, recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create table ouf_onboarding.csv_review (
  practice_id uuid, revision int, challenge_id uuid not null unique references ouf_onboarding.approval_challenge,
  review_version int not null check(review_version>0), term_configuration text not null,
  tenant_id text not null, subject_id text not null, command_key text not null, request_hash char(71) not null,
  primary key(practice_id,revision,review_version), unique(tenant_id,subject_id,command_key),
  foreign key(practice_id,revision) references ouf_onboarding.csv_receipt
);
create table ouf_onboarding.csv_transition (
  practice_id uuid, version int check(version>0), pin_version int, revision int not null check(revision>=0),
  check ((version=1 and pin_version is null) or (version>1 and pin_version is not null)),
  phase text not null check(phase in ('DRAFT','VERIFYING','PASS','BLOCKED','IN_REVIEW','CHANGES_REQUESTED','REJECTED','APPROVED','STALE')),
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,version),
  foreign key(practice_id,pin_version) references ouf_onboarding.csv_pin
);

create function ouf_onboarding.guard_csv_draft() returns trigger language plpgsql as $$
begin
  if exists(select from ouf_onboarding.csv_practice where practice_id=old.onboarding_version_id)
      and (new.configuration is distinct from old.configuration or new.source_id<>old.source_id
           or new.state not in ('DRAFT','REVOKED')) then
    raise check_violation using message='CSV practice requires a verified executable revision';
  end if;
  return new;
end $$;
create trigger csv_guard before update on ouf_onboarding.onboarding_version
  for each row execute function ouf_onboarding.guard_csv_draft();

create trigger csv_practice_immutable before update or delete on ouf_onboarding.csv_practice
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger csv_pin_immutable before update or delete on ouf_onboarding.csv_pin
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger csv_revision_immutable before update or delete on ouf_onboarding.csv_revision
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger csv_receipt_immutable before update or delete on ouf_onboarding.csv_receipt
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger csv_review_immutable before update or delete on ouf_onboarding.csv_review
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create trigger csv_transition_immutable before update or delete on ouf_onboarding.csv_transition
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
