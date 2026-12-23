-- Keep the choice even if the first catalog read is interrupted before PIN.
alter table ouf_onboarding.csv_practice add column codelist_selection text;
alter table ouf_onboarding.codelist_practice
  drop constraint codelist_practice_profile_check,
  add constraint codelist_practice_profile_check check (profile in ('ouf.codelist.v1','ouf.codelist.v2'));
