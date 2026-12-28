-- A draft that no card has ever shown may be taken over by the next analysis of the same person on the same file.
-- One file still has one practice in use: the first has no predecessor, and each practice has one successor at most.
alter table ouf_onboarding.csv_practice
  drop constraint csv_practice_asset_id_key,
  drop constraint csv_practice_profile_id_key,
  add column predecessor uuid unique references ouf_onboarding.csv_practice check (predecessor<>practice_id);
create unique index csv_practice_first_of_file on ouf_onboarding.csv_practice(asset_id) where predecessor is null;
create index csv_practice_file on ouf_onboarding.csv_practice(asset_id);
create index csv_practice_profile on ouf_onboarding.csv_practice(profile_id);

-- V116, where the metadata may also describe the draft that was taken over.
create or replace function ouf_onboarding.csv_source_file(practice uuid,metadata jsonb) returns boolean language sql stable as $$
  select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_practice o
      on o.source_id=p.source_id and (o.tenant_id,o.issuer,o.subject_id)=(p.tenant_id,p.issuer,p.subject_id)
        and (o.practice_id=p.practice_id or o.base_practice is null and (p.base_practice is not null or p.predecessor is not null))
    where p.practice_id=practice and metadata->>'managedTenantId'=o.tenant_id
      and metadata->>'managedFileAssetId'=o.asset_id::text and metadata->>'fileProfileId'=o.profile_id::text
      and metadata->>'contentHash'=o.source_document::jsonb#>>'{observed,fileHash}')
$$;
