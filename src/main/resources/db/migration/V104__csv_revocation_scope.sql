-- A revocation concerns the client it names. It also ends the source when that client was the reader in force at the
-- moment of the recording: the fact is written once, because a later change of reader must not open the source again.
-- Existing rows, and those of the previous version, keep the effect they had: they end the source.
alter table ouf_authorization.row_iam_revocation add column closes boolean not null default true;

-- When a policy began to apply, by the clock of the database and after the lock on the active policy. It says when a
-- client stopped being the reader. The changes made before this table are not known, and are not reconstructed.
create table ouf_authorization.policy_activation (
  activation bigint generated always as identity primary key,
  bundle_id text not null, version bigint not null, activated_at timestamptz not null,
  foreign key (bundle_id,version) references ouf_authorization.policy_bundle(bundle_id,version)
);
create trigger policy_activation_immutable before update or delete on ouf_authorization.policy_activation
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
insert into ouf_authorization.policy_activation(bundle_id,version,activated_at)
  select bundle_id,version,activated_at from ouf_authorization.active_policy_bundle;

create function ouf_authorization.record_policy_activation() returns trigger language plpgsql as $$
begin
  insert into ouf_authorization.policy_activation(bundle_id,version,activated_at)
    values(new.bundle_id,new.version,clock_timestamp());
  return null;
end $$;
create trigger policy_activated after insert or update of bundle_id,version on ouf_authorization.active_policy_bundle
  for each row execute function ouf_authorization.record_policy_activation();
