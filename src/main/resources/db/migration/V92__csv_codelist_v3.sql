alter table ouf_onboarding.codelist_practice
  drop constraint codelist_practice_profile_check,
  add constraint codelist_practice_profile_check check (profile in ('ouf.codelist.v1','ouf.codelist.v2','ouf.codelist.v3'));

-- One durable reservation per revision across automatic recovery windows.
create index csv_assessment_v3_due on ouf_onboarding.api_fetch_recovery(tenant_id,retry_at,incident_id)
  where binding_ref='csv-assessment-v3';

-- Prevent legacy backfill from duplicating a registered verification.
create or replace function ouf_onboarding.csv_legacy_assessment() returns trigger language plpgsql as $$
begin
  if exists (select from ouf_onboarding.csv_reader_proofs
             where practice_id=split_part(new.resource_key,':',1)::uuid)
     or exists (select from ouf_onboarding.csv_practice p
                where p.practice_id=split_part(new.resource_key,':',1)::uuid
                  and p.codelist_selection::jsonb#>>'{extensions,0}'='ouf.codelist.v3'
                  and not exists (select from ouf_onboarding.csv_codelist_revocation r where r.practice_id=p.practice_id))
  then return null; end if;
  return new;
end $$;
