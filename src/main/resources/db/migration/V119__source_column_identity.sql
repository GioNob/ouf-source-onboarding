-- Internal, append only. No changes or reverse constraints on existing writers.
create table ouf_onboarding.source_column (
  source_column_ref uuid primary key,
  tenant_id text not null,
  source_id text not null,
  kind text not null check (kind in ('CSV','API','PATH')),
  unique (tenant_id,source_id,kind,source_column_ref)
);

create table ouf_onboarding.source_column_version (
  tenant_id text not null,
  source_id text not null,
  kind text not null,
  version_ref uuid not null,
  ordinal integer not null check (ordinal>=0),
  field text collate "C" not null,
  source_column_ref uuid not null,
  possible_ref uuid,
  decision_ref uuid,
  primary key (kind,version_ref,ordinal),
  unique (kind,version_ref,source_column_ref),
  foreign key (tenant_id,source_id,kind,source_column_ref)
    references ouf_onboarding.source_column(tenant_id,source_id,kind,source_column_ref),
  foreign key (tenant_id,source_id,kind,possible_ref)
    references ouf_onboarding.source_column(tenant_id,source_id,kind,source_column_ref),
  check (possible_ref<>source_column_ref),
  check (decision_ref is null or possible_ref is null)
);

-- Pointers can exceed the B-tree entry limit. Equality for continuity always uses the full field.
create function ouf_onboarding.source_column_field_key(field text) returns bytea
  immutable strict language sql as $$ select sha256(convert_to(field,'UTF8')) $$;
create unique index source_column_field on ouf_onboarding.source_column_version
  (kind,version_ref,ouf_onboarding.source_column_field_key(field));
create index source_column_history on ouf_onboarding.source_column_version(tenant_id,source_id,kind,version_ref);

create function ouf_onboarding.reject_source_column_mutation() returns trigger language plpgsql as $$
begin
  raise exception 'SOURCE_COLUMN_IMMUTABLE' using errcode='integrity_constraint_violation';
end $$;
create trigger source_column_immutable before update or delete on ouf_onboarding.source_column
  for each row execute function ouf_onboarding.reject_source_column_mutation();
create trigger source_column_version_immutable before update or delete on ouf_onboarding.source_column_version
  for each row execute function ouf_onboarding.reject_source_column_mutation();
