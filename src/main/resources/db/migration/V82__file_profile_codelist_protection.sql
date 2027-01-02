-- codelist-v1 was never enabled in production before this migration.
alter table ouf_onboarding.file_profile
  add column codelist_protected boolean not null default false;

-- Keep V5 immutability except for a one-way promotion of the marker.
create or replace function ouf_onboarding.reject_file_profile_change() returns trigger language plpgsql as $$
begin
  if tg_op='UPDATE' and not old.codelist_protected and new.codelist_protected then
    old.codelist_protected := true;
    if new is not distinct from old then return new; end if;
  end if;
  raise exception using errcode='23001', message='file_profile is immutable';
end $$;

-- The CSV practice pins a previously created profile. Protect it as soon
-- as verification starts, including attempts that never produce a receipt.
create function ouf_onboarding.protect_codelist_profile() returns trigger language plpgsql as $$
begin
  update ouf_onboarding.file_profile f set codelist_protected=true
    from ouf_onboarding.csv_practice p
    where p.tenant_id=new.tenant_id and p.practice_id=new.practice_id
      and f.profile_id=p.profile_id and f.asset_id=p.asset_id and not f.codelist_protected;
  return new;
end $$;

create trigger protect_preliminary_profile after insert on ouf_onboarding.codelist_preliminary
  for each row when (new.basis='CSV_FILE') execute function ouf_onboarding.protect_codelist_profile();
create trigger protect_practice_profile after insert on ouf_onboarding.codelist_practice
  for each row execute function ouf_onboarding.protect_codelist_profile();
