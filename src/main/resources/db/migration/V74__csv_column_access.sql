-- Only practices created with the option may adopt the new policy.
alter table ouf_onboarding.csv_practice add column column_access_enabled boolean not null default false;
alter table ouf_onboarding.csv_revision add column personal_warnings text;

-- A no-op consumes its key too, but never changes the origin of a revision.
create table ouf_onboarding.csv_access_command (
  tenant_id text not null, issuer text not null, subject_id text not null, command_key uuid not null,
  recorded_at timestamptz not null default clock_timestamp(), request_hash char(71) not null,
  practice_id uuid not null, challenge_id uuid not null references ouf_onboarding.csv_review(challenge_id),
  from_revision int not null, revision int not null, origin_revision int not null,
  origin_basis_hash char(71) not null, open_ordinals jsonb not null, checked_ordinals jsonb not null,
  primary key(tenant_id,issuer,subject_id,command_key),
  foreign key(practice_id,from_revision) references ouf_onboarding.csv_revision,
  foreign key(practice_id,origin_revision) references ouf_onboarding.csv_revision,
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision,
  check (origin_revision<=from_revision and revision in (from_revision,from_revision+1)),
  check (jsonb_array_length(open_ordinals)<=1024 and jsonb_array_length(checked_ordinals)<=1024)
);
create unique index csv_access_revision on ouf_onboarding.csv_access_command(practice_id,revision)
  where revision>from_revision;
create trigger csv_access_immutable before update or delete on ouf_onboarding.csv_access_command
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
