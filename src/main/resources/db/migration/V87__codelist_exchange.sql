-- Preliminary selectors, attestations and hashes.
alter table ouf_onboarding.codelist_preliminary
    add column verification_pin integer check (verification_pin > 0),
    add column attestation char(71),
    add column mandate_hash char(71),
    add column api_pin text,
    add column api_profile_hash char(71),
    add column api_batch char(64),
    add column profile_id uuid,
    add column expires_at timestamptz,
    add constraint codelist_mandate_binding check (mandate_hash is null or
      (basis='FIRST_API_LOT' and api_pin is not null and api_batch is not null and api_profile_hash is not null
       and profile_id is not null and expires_at is not null));
create index codelist_evidence_pin on ouf_onboarding.codelist_preliminary
    (tenant_id,practice_id,verification_pin) where attestation is not null;
create index codelist_api_pin on ouf_onboarding.codelist_preliminary
    (tenant_id,profile_id) where mandate_hash is not null;
alter table ouf_onboarding.csv_revision add column proposal_hash char(71);

-- Probe frequency belongs to the incident, including across confirmation attempts.
alter table ouf_onboarding.api_fetch_recovery
  add column next_probe_at timestamptz;
update ouf_onboarding.api_fetch_recovery set last_code='SOURCE_OUTCOME_UNKNOWN'
  where binding_ref like 'codelist-v1:%' and (paused or fence is not null or attempts>0) and last_code is null;

-- The candidate owns the reservation. Each finite preflight has its own immutable ACK.
create table ouf_onboarding.row_periodic_preflight_issue (
  publication_id uuid not null references ouf_onboarding.row_periodic_preflight,
  sequence_no bigint not null check (sequence_no>0),
  facts text not null, preflight_hash text not null unique,
  created_at timestamptz not null default clock_timestamp(),
  primary key(publication_id,sequence_no)
);
insert into ouf_onboarding.row_periodic_preflight_issue
  select publication_id,1,facts,preflight_hash,created_at from ouf_onboarding.row_periodic_preflight;
create trigger row_preflight_issue_immutable before update or delete on ouf_onboarding.row_periodic_preflight_issue
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
alter table ouf_onboarding.row_periodic_ack
  drop constraint row_periodic_ack_preflight_hash_fkey,
  add foreign key(preflight_hash) references ouf_onboarding.row_periodic_preflight_issue(preflight_hash);
-- V86 reserved PREFLIGHT:H(P). P already contains H(candidate), even after expiry.
-- Keep incident identities (and therefore sessions), fences and all deadlines intact.
update ouf_onboarding.api_fetch_recovery r
   set resource_key='PREFLIGHT:'||(p.facts::jsonb->>'candidateHash')
  from ouf_onboarding.row_periodic_preflight p
 where r.tenant_id=p.tenant_id and r.binding_ref='row-periodic:ONBOARDING'
   and r.resource_key='PREFLIGHT:'||p.preflight_hash;
update ouf_onboarding.api_fetch_incident i
   set resource_key='PREFLIGHT:'||(p.facts::jsonb->>'candidateHash')
  from ouf_onboarding.row_periodic_preflight p
 where i.tenant_id=p.tenant_id and i.binding_ref='row-periodic:ONBOARDING'
   and i.resource_key='PREFLIGHT:'||p.preflight_hash;

alter table ouf_onboarding.row_periodic_preflight drop column facts, drop column preflight_hash;

-- Temporary authority for Semantic's pin read. Only a saved revision binds the practice.
create table ouf_onboarding.csv_pending_verification (
  practice_id uuid not null references ouf_onboarding.csv_practice,
  draft_version integer not null, batch_id text not null, analysis_id uuid not null,
  token uuid not null, expires_at timestamptz not null,
  primary key (practice_id,token)
);

-- Keep the predecessor's entire profile projection structural, including samples.
create table ouf_onboarding.codelist_profile_values (
  profile_id uuid primary key references ouf_onboarding.file_profile deferrable initially deferred,
  distinct_cell_values text, redacted_sample jsonb not null, unit_samples jsonb not null
);
create trigger codelist_profile_values_immutable before update or delete on ouf_onboarding.codelist_profile_values
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

create function ouf_onboarding.isolate_profile_values() returns trigger language plpgsql as $$
declare
  units text;
  samples jsonb := '{}';
begin
  if tg_op='INSERT' then
    perform pg_advisory_xact_lock(hashtextextended(new.asset_id::text,0));
    if new.codelist_protected then
      update ouf_onboarding.file_profile set codelist_protected=true
        where asset_id=new.asset_id and not codelist_protected;
    else
      new.codelist_protected := exists(select from ouf_onboarding.file_profile
        where asset_id=new.asset_id and codelist_protected);
    end if;
  end if;
  if not new.codelist_protected then return new; end if;
  foreach units in array array['layers','sheets'] loop
    if jsonb_typeof(new.metadata->units)='array' then
      samples := samples || jsonb_build_object(units,(select jsonb_agg(item->'sample' order by n)
        from jsonb_array_elements(new.metadata->units) with ordinality as u(item,n)));
      new.metadata := jsonb_set(new.metadata,array[units],coalesce((select jsonb_agg(item-'sample' order by n)
        from jsonb_array_elements(new.metadata->units) with ordinality as u(item,n)),'[]'::jsonb));
    end if;
  end loop;
  insert into ouf_onboarding.codelist_profile_values
    values(new.profile_id,new.distinct_cell_values,new.redacted_sample,samples);
  new.distinct_cell_values := null;
  new.redacted_sample := '[]';
  return new;
end $$;

-- Promotion is first checked by file_profile_immutable. Then move the values atomically.
create trigger isolate_profile_values before insert or update on ouf_onboarding.file_profile
  for each row execute function ouf_onboarding.isolate_profile_values();

create or replace function ouf_onboarding.protect_codelist_profile() returns trigger language plpgsql as $$
declare asset uuid;
begin
  select asset_id into asset from ouf_onboarding.csv_practice
    where tenant_id=new.tenant_id and practice_id=new.practice_id;
  if asset is not null then
    perform pg_advisory_xact_lock(hashtextextended(asset::text,0));
    update ouf_onboarding.file_profile set codelist_protected=true
      where asset_id=asset and not codelist_protected;
  end if;
  return new;
end $$;

-- Migrate existing protected assets under the exclusive DDL lock in this transaction.
alter table ouf_onboarding.file_profile disable trigger file_profile_immutable;
update ouf_onboarding.file_profile f set codelist_protected=true
  where exists(select from ouf_onboarding.file_profile p where p.asset_id=f.asset_id and p.codelist_protected);
set constraints all immediate;
alter table ouf_onboarding.file_profile enable trigger file_profile_immutable;
alter table ouf_onboarding.file_profile add constraint protected_profile_structure
  check(not codelist_protected or (distinct_cell_values is null and redacted_sample='[]'::jsonb));
