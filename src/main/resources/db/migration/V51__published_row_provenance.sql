-- Keep the publication invariant when a predecessor writes to the retained schema.
create function ouf_onboarding.require_published_row_provenance() returns trigger
language plpgsql as $$
declare
  expected jsonb;
begin
  select v.configuration -> 'provenanceMappings' into expected
    from ouf_onboarding.onboarding_version v
    where v.onboarding_version_id = new.onboarding_version_id;

  if expected is not null and (new.bundle -> 'provenanceMappings') is distinct from expected then
    raise check_violation using
      message = 'Published bundle must retain the approved ROW provenance mappings',
      constraint = 'published_row_provenance_matches_configuration';
  end if;
  return new;
end;
$$;

create trigger published_row_provenance_matches_configuration
before insert or update of bundle, onboarding_version_id on ouf_onboarding.published_configuration
for each row execute function ouf_onboarding.require_published_row_provenance();
