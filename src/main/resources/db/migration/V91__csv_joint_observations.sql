-- Keep the choice even if the first catalog read is interrupted before PIN.
alter table ouf_onboarding.csv_practice add column codelist_selection text;
-- Original proposal and leaf dependencies stay local to the immutable revision.
alter table ouf_onboarding.csv_revision add column codelist_proposals text;
create table ouf_onboarding.csv_codelist_revocation (
  practice_id uuid primary key,
  pin_version integer not null check (pin_version>1),
  foreign key (practice_id,pin_version) references ouf_onboarding.csv_pin
);
create trigger csv_codelist_revocation_immutable before update or delete on ouf_onboarding.csv_codelist_revocation
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
alter table ouf_onboarding.codelist_practice
  drop constraint codelist_practice_profile_check,
  add constraint codelist_practice_profile_check check (profile in ('ouf.codelist.v1','ouf.codelist.v2'));
