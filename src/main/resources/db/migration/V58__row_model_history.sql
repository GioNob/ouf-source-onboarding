-- Additive after V57. No v1 reader or writer sees row-model events.
create table ouf_onboarding.row_model_history (
    tenant_id text not null,
    analysis_id uuid not null,
    practice_id uuid not null references ouf_onboarding.api_conversation(practice_id),
    version integer not null check (version > 0),
    actor text not null,
    auth_context text not null,
    event_id uuid not null unique,
    request_hash char(71) not null,
    material text not null,
    material_hash char(71) not null,
    recorded_at timestamptz not null default clock_timestamp(),
    primary key(tenant_id, analysis_id, version)
);
create index row_model_practice on ouf_onboarding.row_model_history(tenant_id,practice_id,analysis_id);
create trigger row_model_history_immutable before update or delete on ouf_onboarding.row_model_history
    for each row execute function ouf_onboarding.reject_api_unit_mutation();
