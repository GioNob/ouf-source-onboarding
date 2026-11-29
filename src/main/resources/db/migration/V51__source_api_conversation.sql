create table ouf_onboarding.api_conversation (
    practice_id uuid primary key,
    tenant_id text not null,
    subject_id text not null,
    binding_ref text not null,
    custody_slot text not null,
    credential_ref text,
    credential_state text not null,
    credential_challenge uuid not null unique,
    credential_expires_at timestamptz not null,
    version bigint not null default 1,
    created_at timestamptz not null default clock_timestamp()
);

create index api_conversation_owner_idx
    on ouf_onboarding.api_conversation (tenant_id, subject_id, practice_id);

create unique index api_conversation_custody_writer_idx
    on ouf_onboarding.api_conversation (tenant_id, custody_slot) where credential_state='CUSTODY_PENDING';

create table ouf_onboarding.api_conversation_selection (
    practice_id uuid not null references ouf_onboarding.api_conversation,
    ordinal integer not null,
    collection text not null,
    source_id text not null,
    prepare_arguments jsonb not null,
    prepare_key uuid not null unique,
    already_bound boolean not null,
    profile_id uuid references ouf_onboarding.api_unit_snapshot,
    completed_at timestamptz,
    primary key (practice_id, ordinal),
    unique (practice_id, collection)
);

create table ouf_onboarding.api_conversation_command (
    tenant_id text not null,
    subject_id text not null,
    command_key uuid not null,
    request_hash text not null,
    practice_id uuid not null references ouf_onboarding.api_conversation,
    receipt jsonb not null,
    primary key (tenant_id, subject_id, command_key)
);

create unique index api_conversation_new_source_idx
    on ouf_onboarding.api_conversation_selection (source_id) where not already_bound;

create table ouf_onboarding.api_conversation_prepare (
    tenant_id text not null,
    subject_id text not null,
    command_key uuid not null,
    practice_id uuid not null,
    collection text not null,
    request_hash text not null,
    primary key (tenant_id,subject_id,command_key),
    foreign key (practice_id,collection) references ouf_onboarding.api_conversation_selection (practice_id,collection)
);

create table ouf_onboarding.api_conversation_cadence (
    practice_id uuid not null,
    collection text not null,
    source_id text not null,
    version_id uuid not null unique references ouf_onboarding.onboarding_version,
    publication_id uuid not null unique,
    publication_ref text not null,
    publication_time text not null,
    canonical_type text not null,
    configuration_hash text not null,
    lock_version bigint not null,
    poll_seconds bigint not null,
    pages_per_poll integer not null,
    expires_at timestamptz not null,
    decision text,
    receipt_id uuid unique,
    decided_at timestamptz,
    decided_by text,
    run_id uuid,
    confirmed_position_ref text,
    primary key (practice_id, collection),
    foreign key (practice_id, collection) references ouf_onboarding.api_conversation_selection (practice_id, collection)
);

create table ouf_onboarding.api_conversation_quota (
    tenant_id text not null,
    limit_ref text not null,
    window_seconds bigint not null,
    publication_id uuid not null references ouf_onboarding.api_conversation_cadence (publication_id),
    requests numeric(24,9) not null,
    primary key (tenant_id, limit_ref, window_seconds, publication_id)
);

create index api_conversation_quota_limit_idx
    on ouf_onboarding.api_conversation_quota (limit_ref, window_seconds);

create table ouf_onboarding.api_conversation_schema_notice (
    tenant_id text not null,
    source_id text not null references ouf_onboarding.source,
    incident_key text not null,
    collection text not null,
    parent_version_id uuid not null references ouf_onboarding.onboarding_version,
    publication_ref text not null,
    frozen_checkpoint_ref text not null,
    observed_schema_ref text not null,
    observed_fingerprint text not null,
    observed_schema_version text not null,
    position_expires_at timestamptz,
    state text not null,
    observed_at timestamptz not null,
    observation_polls bigint not null,
    differences jsonb not null,
    primary key (tenant_id, source_id, incident_key)
);

create table ouf_onboarding.api_conversation_schema_revision (
    tenant_id text not null,
    source_id text not null,
    incident_key text not null,
    observed_schema_ref text not null,
    command_key text not null,
    request_hash text not null,
    version_id uuid not null unique references ouf_onboarding.onboarding_version,
    primary key (tenant_id, source_id, incident_key, observed_schema_ref),
    unique (tenant_id, source_id, command_key),
    foreign key (tenant_id,source_id,incident_key)
        references ouf_onboarding.api_conversation_schema_notice (tenant_id,source_id,incident_key)
);

-- A V50 binary can still serve legacy sources. It cannot publish a selected
-- D-109 source through its older approval/activation route.
create function ouf_onboarding.require_api_time_zero() returns trigger
language plpgsql as $$
begin
    if exists (
        select 1 from ouf_onboarding.api_conversation_selection s
        join ouf_onboarding.api_conversation p using (practice_id)
        where s.source_id = new.source_id and not s.already_bound
          and not exists (
            select 1 from ouf_onboarding.api_conversation_cadence c
            where c.practice_id = s.practice_id and c.collection = s.collection
              and c.version_id = new.onboarding_version_id and c.publication_id = new.publication_id
              and c.decision = 'CONFIRMED' and c.receipt_id is not null
          )
          and not exists (
            select 1 from ouf_onboarding.api_conversation_cadence c
            join ouf_onboarding.published_configuration previous on previous.publication_id = c.publication_id
            where c.practice_id = s.practice_id and c.collection = s.collection
          )
    ) then
        raise exception 'ONB_API_TIME_ZERO_CONFIRMATION_REQUIRED' using errcode = '23514';
    end if;
    return new;
end;
$$;

create trigger api_conversation_publication_gate before insert on ouf_onboarding.published_configuration
for each row execute function ouf_onboarding.require_api_time_zero();

-- Fence a schema review even when an older owner attempts the publication.
create function ouf_onboarding.require_current_api_schema() returns trigger
language plpgsql as $$
begin
    if exists (
        select 1 from ouf_onboarding.api_conversation_schema_revision r
        join ouf_onboarding.api_conversation_schema_notice n using (tenant_id,source_id,incident_key)
        where r.version_id = new.onboarding_version_id
          and (n.state <> 'OPEN' or n.observed_schema_ref <> r.observed_schema_ref
            or n.position_expires_at <= clock_timestamp())
    ) then
        raise exception 'ONB_API_SCHEMA_OBSERVATION_CHANGED' using errcode = '23514';
    end if;
    return new;
end;
$$;

create trigger api_conversation_schema_publication_gate before insert on ouf_onboarding.published_configuration
for each row execute function ouf_onboarding.require_current_api_schema();
