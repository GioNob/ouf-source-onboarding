alter table ouf_onboarding.api_conversation_cadence
    add column quota_expires_at timestamptz;

alter table ouf_onboarding.api_conversation_schema_notice
    add column observation_generation bigint not null default 1;

alter table ouf_onboarding.api_conversation_schema_revision
    add column observation_generation bigint not null default 1;

with stale as (
    select r.version_id, -row_number() over (partition by r.tenant_id,r.source_id,r.incident_key order by r.version_id) generation
    from ouf_onboarding.api_conversation_schema_revision r
    join ouf_onboarding.api_conversation_schema_notice n using (tenant_id,source_id,incident_key)
    where r.observed_schema_ref<>n.observed_schema_ref
)
update ouf_onboarding.api_conversation_schema_revision r set observation_generation=stale.generation
from stale where r.version_id=stale.version_id;

alter table ouf_onboarding.api_conversation_schema_revision
    drop constraint api_conversation_schema_revision_pkey,
    add primary key (tenant_id,source_id,incident_key,observation_generation);

create or replace function ouf_onboarding.require_api_time_zero() returns trigger
language plpgsql as $$
declare quota_ref text;
begin
    if exists (select 1 from ouf_onboarding.api_conversation_cadence where version_id=new.onboarding_version_id)
        or (exists (select 1 from ouf_onboarding.api_conversation_selection s where s.source_id=new.source_id
              and (not s.already_bound or s.profile_id is not null))
            and not exists (select 1 from ouf_onboarding.published_configuration where source_id=new.source_id)) then
        for quota_ref in
            select distinct limit_ref from ouf_onboarding.api_conversation_quota
            where publication_id=new.publication_id order by limit_ref
        loop
            perform pg_advisory_xact_lock(hashtextextended('api-conversation:quota:'||quota_ref,0));
        end loop;
        if not exists (
            select 1 from ouf_onboarding.api_conversation_cadence c
            where c.source_id=new.source_id and c.version_id=new.onboarding_version_id and c.publication_id=new.publication_id
              and c.decision='CONFIRMED' and c.receipt_id is not null
              and coalesce(c.quota_expires_at,c.expires_at)>clock_timestamp()
        ) then
            raise exception 'ONB_API_TIME_ZERO_CONFIRMATION_REQUIRED' using errcode = '23514';
        end if;
    end if;
    return new;
end;
$$;

create or replace function ouf_onboarding.require_current_api_schema() returns trigger
language plpgsql as $$
declare stale boolean;
begin
    select n.state <> 'OPEN' or n.observation_generation <> r.observation_generation
        or n.observed_schema_ref <> r.observed_schema_ref or n.position_expires_at <= clock_timestamp()
    into stale
    from ouf_onboarding.api_conversation_schema_revision r
    join ouf_onboarding.api_conversation_schema_notice n using (tenant_id,source_id,incident_key)
    where r.version_id = new.onboarding_version_id
    for share of n;
    if stale then
        raise exception 'ONB_API_SCHEMA_OBSERVATION_CHANGED' using errcode = '23514';
    end if;
    return new;
end;
$$;
