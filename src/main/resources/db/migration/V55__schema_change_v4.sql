-- Predecessor d114eec (sprint-03/task-73b), after V52. Legacy writers can omit all new columns.
alter table ouf_onboarding.api_conversation_schema_notice
    add column notice_id uuid not null default gen_random_uuid(),
    add column expected_schema_ref text,
    add column first_observed_at timestamptz,
    add column observed_epoch text,
    add column observed_schema jsonb,
    add column position_state text,
    add column gap_from_checkpoint_ref text,
    add column review_parent_version_id uuid references ouf_onboarding.onboarding_version,
    add column resolution_reason text;

create unique index api_conversation_schema_notice_id_idx
    on ouf_onboarding.api_conversation_schema_notice (notice_id);

create table ouf_onboarding.api_schema_review_comparison (
    version_id uuid primary key references ouf_onboarding.api_conversation_schema_revision (version_id),
    fingerprint text not null,
    comparison jsonb not null,
    approved_challenge_id uuid references ouf_onboarding.approval_challenge (challenge_id)
);

-- A restarted predecessor can write legacy notices. A comparison-bound candidate
-- still requires its own approval evidence and a current readiness lease.
create function ouf_onboarding.require_schema_review_proof() returns trigger
language plpgsql as $$
begin
    if exists (
        select 1 from ouf_onboarding.api_schema_review_comparison c
        where c.version_id=new.onboarding_version_id and not exists (
            select 1 from ouf_onboarding.approval_challenge a
            where a.challenge_id=c.approved_challenge_id and a.onboarding_version_id=c.version_id
                and a.status='CONFIRMED'
        )
    ) then
        raise exception 'ONB_API_SCHEMA_COMPARISON_STALE' using errcode = '23514';
    end if;
    return new;
end;
$$;

create trigger api_schema_review_approval_guard before update of state on ouf_onboarding.onboarding_version
for each row when (new.state='APPROVED') execute function ouf_onboarding.require_schema_review_proof();

create function ouf_onboarding.require_schema_review_readiness() returns trigger
language plpgsql as $$
begin
    if exists (
        select 1 from ouf_onboarding.api_schema_review_comparison c
        where c.version_id=new.onboarding_version_id and not exists (
            select 1 from ouf_onboarding.managed_onboarding_review r
            where r.challenge_id=c.approved_challenge_id and r.onboarding_version_id=c.version_id
                and r.readiness_phase='ACTIVATING' and r.readiness_lease_until>clock_timestamp()
        )
    ) then
        raise exception 'ONB_API_SCHEMA_READINESS_REQUIRED' using errcode = '23514';
    end if;
    return new;
end;
$$;

create trigger api_schema_review_readiness_guard before insert on ouf_onboarding.published_configuration
for each row execute function ouf_onboarding.require_schema_review_readiness();
