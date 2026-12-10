-- Keep pinned FILE mandates unreadable to older binaries that cannot verify the pin.
create table ouf_authorization.analysis_mandate_file_unit (
    like ouf_authorization.analysis_mandate including all,
    unit_ref text not null check (unit_ref ~ '^(table:0|sheet:(0|[1-9][0-9]{0,3}))$'),
    profile_version integer not null check (profile_version > 0),
    foreign key (profile_id) references ouf_onboarding.file_profile (profile_id)
);

-- Older writers take the analysis lock and can only see their own registries.
-- Retain the V56 issue-key lock and guard both older tables against pinned FILE collisions.
create or replace function ouf_authorization.guard_file_mandate_api_namespace() returns trigger
language plpgsql as $$
begin
    perform pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
        new.installation, new.issuer, new.tenant, new.subject_id, new.issue_key::text)::text, 105));
    if tg_table_name = 'analysis_mandate' and exists (select 1 from ouf_authorization.analysis_mandate_api
        where installation = new.installation and (analysis_id = new.analysis_id or (
            issuer = new.issuer and tenant = new.tenant and subject_id = new.subject_id and issue_key = new.issue_key))) then
        raise check_violation using message = 'D-104 API mandate already owns the analysis or issue key';
    end if;
    if exists (select 1 from ouf_authorization.analysis_mandate_file_unit
        where installation = new.installation and (analysis_id = new.analysis_id or (
            issuer = new.issuer and tenant = new.tenant and subject_id = new.subject_id and issue_key = new.issue_key))) then
        raise check_violation using message = 'D-104 FILE unit mandate already owns the analysis or issue key';
    end if;
    return new;
end;
$$;

create trigger analysis_mandate_api_file_unit_namespace before insert on ouf_authorization.analysis_mandate_api
    for each row execute function ouf_authorization.guard_file_mandate_api_namespace();
