-- V49 readers must only see file mandates with a real asset UUID (D-080).
create table ouf_authorization.analysis_mandate_api (
    like ouf_authorization.analysis_mandate including all
);

alter table ouf_authorization.analysis_mandate_api
    drop column asset_id,
    add column unit_ref text not null check (unit_ref ~ '^collection:(0|[1-9][0-9]{0,3})$'),
    add column profile_version integer not null check (profile_version > 0),
    add foreign key (profile_id) references ouf_onboarding.api_unit_snapshot (profile_id);

-- The candidate checks both registries. A V49 writer cannot see the API registry,
-- so guard its inserts against claiming an existing API analysis or issue key.
create function ouf_authorization.guard_file_mandate_api_namespace() returns trigger
language plpgsql as $$
begin
    perform pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
        new.installation, new.issuer, new.tenant, new.subject_id, new.issue_key::text)::text, 105));
    if exists (select 1 from ouf_authorization.analysis_mandate_api
        where installation = new.installation and (analysis_id = new.analysis_id or (
            issuer = new.issuer and tenant = new.tenant and subject_id = new.subject_id and issue_key = new.issue_key))) then
        raise check_violation using message = 'D-104 API mandate already owns the analysis or issue key';
    end if;
    return new;
end;
$$;

create trigger analysis_mandate_api_namespace before insert on ouf_authorization.analysis_mandate
    for each row execute function ouf_authorization.guard_file_mandate_api_namespace();
