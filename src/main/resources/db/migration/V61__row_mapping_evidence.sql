-- V60 writers keep their original column lists and can ignore the new tables.
create table ouf_onboarding.row_csv_binding (
  practice_id uuid primary key references ouf_onboarding.onboarding_version(onboarding_version_id),
  tenant_id text not null, issuer text not null, subject_id text not null, batch_id char(64) not null,
  analysis_id uuid not null, unit_pin text not null, draft_version bigint not null, binding_hash char(71) not null,
  unique (tenant_id, analysis_id), unique (tenant_id,issuer,subject_id,batch_id,unit_pin)
);
create trigger row_csv_binding_immutable before update or delete on ouf_onboarding.row_csv_binding
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

alter table ouf_onboarding.approval_challenge add column config_revision bigint;
alter table ouf_onboarding.approval_decision add column config_revision bigint;

-- Stable native identity and timestamp across loss of an acknowledgement or a restart.
create table ouf_onboarding.row_publication_seed (
  version_id uuid primary key references ouf_onboarding.onboarding_version(onboarding_version_id),
  publication_id uuid not null unique, publication_time text not null, configuration_hash char(71) not null
);
create trigger row_seed_immutable before update or delete on ouf_onboarding.row_publication_seed
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

create table ouf_onboarding.row_mapping_check (
  challenge_id uuid not null references ouf_onboarding.approval_challenge(challenge_id),
  generation bigint not null, candidate_hash char(71) not null, archive text not null,
  publication_id uuid not null, primary key(challenge_id,generation)
);
create trigger row_mapping_check_immutable before update or delete on ouf_onboarding.row_mapping_check
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

create table ouf_onboarding.row_mapping_withdrawal_outbox (
  event_id uuid primary key default gen_random_uuid(), tenant_id text not null, source_id text not null,
  scope text not null unique references ouf_onboarding.row_mapping_bundle(bundle_ref),
  sequence bigint not null, version uuid not null, effective_at timestamptz not null default clock_timestamp(),
  unique(tenant_id,source_id,sequence)
);
create function ouf_onboarding.row_withdrawal() returns trigger language plpgsql as $$
begin
  -- Same source fence for explicit version revocation and disabling the whole source.
  perform 1 from ouf_onboarding.source where source_id=new.source_id for update;
  insert into ouf_onboarding.row_mapping_withdrawal_outbox(tenant_id,source_id,scope,sequence,version)
    select b.tenant_id,b.source_id,b.bundle_ref,
        (select count(*) from ouf_onboarding.row_mapping_withdrawal_outbox w
           where w.tenant_id=b.tenant_id and w.source_id=b.source_id)
        + row_number() over(partition by b.tenant_id,b.source_id order by b.bundle_ref),p.onboarding_version_id
    from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.published_configuration p using(publication_id,source_id)
    where b.source_id=new.source_id and (tg_table_name='source'
        or p.onboarding_version_id=(to_jsonb(new)->>'onboarding_version_id')::uuid)
      and not exists(select 1 from ouf_onboarding.row_mapping_withdrawal_outbox w where w.scope=b.bundle_ref);
  return new;
end $$;
create trigger row_source_disabled after update of status on ouf_onboarding.source
  for each row when (new.status='DISABLED' and old.status is distinct from new.status)
  execute function ouf_onboarding.row_withdrawal();
create trigger row_version_revoked after update of state on ouf_onboarding.onboarding_version
  for each row when (new.state='REVOKED' and old.state is distinct from new.state)
  execute function ouf_onboarding.row_withdrawal();
