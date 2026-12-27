-- D-216. One immutable entry per confirmed version, including a reset.
create table ouf_onboarding.certificate_settings (
  tenant_id text not null,
  version int not null check (version>0),
  previous_settings jsonb not null,
  settings jsonb not null check (settings<>previous_settings),
  changed_by text not null check (length(changed_by) between 1 and 128 and btrim(changed_by)<>''),
  issuer text not null,
  authentication_context_ref text not null,
  command_key uuid not null,
  changed_at timestamptz not null,
  primary key (tenant_id,version),
  unique (tenant_id,command_key)
);
create trigger certificate_settings_immutable before update or delete on ouf_onboarding.certificate_settings
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
