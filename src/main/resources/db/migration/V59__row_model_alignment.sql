-- V56 API mandates and V58 history remain readable. Legacy writes omit both discriminators.
alter table ouf_authorization.analysis_mandate_api
    add column discovery_kind text,
    add column discovery_version integer,
    add constraint api_discovery_pair check (
        (discovery_kind is null and discovery_version is null) or
        (discovery_kind is not null and discovery_version is not null and
         discovery_kind = 'API_SCHEMA' and discovery_version = 1 and unit_ref = 'collection:0'));

create table ouf_onboarding.row_model_batch (
    tenant_id text not null,
    batch_id text not null check (batch_id ~ '^[0-9a-f]{64}$'),
    analysis_id uuid not null,
    practice_id uuid not null references ouf_onboarding.api_conversation(practice_id),
    primary key(tenant_id, batch_id),
    unique(tenant_id, analysis_id)
);
create trigger row_model_batch_immutable before update or delete on ouf_onboarding.row_model_batch
    for each row execute function ouf_onboarding.reject_api_unit_mutation();

create table ouf_onboarding.row_model_command (
    tenant_id text not null,
    command_key uuid not null,
    request_hash char(71) not null,
    analysis_id uuid not null,
    primary key(tenant_id, command_key)
);
create table ouf_onboarding.row_model_catalog_event (
    tenant_id text not null,
    event_id text not null,
    request_hash char(71) not null,
    completed boolean not null default false,
    primary key(tenant_id, event_id)
);
