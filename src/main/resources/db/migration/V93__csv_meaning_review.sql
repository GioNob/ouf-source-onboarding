-- Practice policy, offers and the MCP representation belong to immutable rows.
alter table ouf_onboarding.csv_practice add column meaning_enabled boolean not null default false;
alter table ouf_onboarding.csv_revision
  add column meaning_offers text,
  add column meaning_basis text,
  add column meaning_references text,
  add column meaning_origin int,
  add constraint csv_meaning_origin foreign key(practice_id,meaning_origin)
    references ouf_onboarding.csv_revision(practice_id,revision),
  add constraint csv_meaning_shape check (
    (meaning_offers is null and meaning_basis is null and meaning_references is null and meaning_origin is null) or
    (meaning_offers is not null and octet_length(meaning_offers)<=1048576 and meaning_basis is not null
     and meaning_references is not null and meaning_origin is not null and meaning_origin between 1 and revision));

create index csv_offered_revision on ouf_onboarding.csv_revision ((practice_id::text),(revision::text))
  where meaning_offers is not null;

-- Each accepted replacement consumes a version, even if it leaves the challenge open.
create table ouf_onboarding.csv_meaning_command (
  tenant_id text not null, issuer text not null, subject_id text not null, command_key uuid not null,
  request_hash char(71) not null, recorded_at timestamptz not null default clock_timestamp(),
  practice_id uuid not null, challenge_id uuid not null references ouf_onboarding.csv_review(challenge_id),
  from_revision integer not null, revision integer not null, version integer not null check(version>0),
  outcome text not null check(outcome in ('SAVED','CONFIRMED','VERIFYING')),
  choices text not null check(octet_length(choices)<=262144),
  primary key(tenant_id,issuer,subject_id,command_key),
  unique(practice_id,version),
  foreign key(practice_id,from_revision) references ouf_onboarding.csv_revision,
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision,
  check(revision=from_revision+case when outcome='VERIFYING' then 1 else 0 end)
);
create unique index csv_meaning_replacement on ouf_onboarding.csv_meaning_command(practice_id,revision)
  where outcome='VERIFYING';
create trigger csv_meaning_command_immutable before update or delete on ouf_onboarding.csv_meaning_command
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Persist the executable basis and its own terms together before dispatching the assessment.
create table ouf_onboarding.csv_meaning_verification (
  practice_id uuid, revision integer, basis text not null, term_configuration text not null,
  primary key(practice_id,revision),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create trigger csv_meaning_verification_immutable before update or delete on ouf_onboarding.csv_meaning_verification
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
