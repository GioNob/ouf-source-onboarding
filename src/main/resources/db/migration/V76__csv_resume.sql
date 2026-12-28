-- A waiting CSV run resumes by itself. Additive: the previous version keeps using its own columns.

-- Routes and workload identities only. "binding" also covers the active policy and is written
-- just for a rollback. NULL: a run confirmed by the previous version, valid for at most 24 hours.
alter table ouf_onboarding.csv_execution
  add column routes_binding char(71),
  add column waiting_since timestamptz,
  add column waiting_reason text;

-- The same reading decision, evaluated again and still allowed under a later policy. The decision
-- already sent to the consumers stays the same, so an unrelated permission cannot end a run.
create table ouf_onboarding.csv_read_confirmation (
  event_id uuid references ouf_onboarding.row_control_event,
  bundle_id text not null,
  bundle_version bigint not null,
  decision_id uuid not null unique, -- audit of the new evaluation
  confirmed_at timestamptz not null default clock_timestamp(),
  primary key(event_id,bundle_id,bundle_version)
);
create trigger csv_read_confirmation_immutable before update or delete on ouf_onboarding.csv_read_confirmation
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Same columns and conditions as V63, except that the active policy may be the one of a confirmation.
create or replace view ouf_onboarding.row_live_decision as
select e.* from ouf_onboarding.row_control_event e
join ouf_onboarding.row_mapping_bundle b on b.bundle_ref=e.bundle_ref
  and b.tenant_id=e.tenant_id and b.source_id=e.source_id
join ouf_onboarding.published_configuration p using(publication_id)
join ouf_onboarding.source s on s.source_id=e.source_id
join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
where e.allowed and p.active and p.source_id=e.source_id and s.status<>'DISABLED'
  and v.onboarding_version_id=e.version_id and v.state='ACTIVE'
  and p.bundle->>'configurationHash'=v.configuration_hash
  and b.artifact::jsonb->>'configurationHash'=v.configuration_hash
  and (b.artifact::jsonb->>'configRevision')::bigint=e.config_revision
  and e.effective_at<=clock_timestamp() and e.fresh_until>clock_timestamp()
  and e.withdrawal_head=ouf_onboarding.row_withdrawal_head(e.tenant_id,e.source_id)
  and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=e.bundle_ref)
  and (select count(*)=e.sequence and max(sequence)=e.sequence
          and count(withdrawal_head)=e.sequence and count(fresh_until)=e.sequence
          and count(config_revision)=e.sequence and bool_and(config_revision=e.config_revision)
          and max(authority_version)=e.authority_version
       from ouf_onboarding.row_control_event n where
       (n.tenant_id,n.source_id,n.producer,n.stream)=(e.tenant_id,e.source_id,e.producer,e.stream))
  and (e.producer='ONBOARDING' or exists(
    select from ouf_authorization.authorization_decision_audit a
    join ouf_authorization.active_policy_bundle ap on ap.singleton_key
      and ((ap.bundle_id,ap.version)=(a.bundle_id,a.bundle_version) or exists(
        select from ouf_onboarding.csv_read_confirmation c where c.event_id=e.event_id
          and (c.bundle_id,c.bundle_version)=(ap.bundle_id,ap.version)))
    where a.decision_id=e.event_id and a.allowed and a.decision_ref=e.decision_ref
      and a.tenant_id=e.tenant_id and a.operation='READ' and a.capability_id='ouf.onboarding.configuration.read'
      and e.grant_ref is not null and e.grant_revision>0
      and e.stream=jsonb_build_array('MAPPING_READ',e.bundle_ref,a.service_principal_id)::text
      and not exists(select from ouf_authorization.row_iam_revocation r where
        (r.tenant_id,r.source_id,r.principal)=(e.tenant_id,e.source_id,a.service_principal_id))));

-- Stopped deliveries are looked up again periodically.
create index row_control_stopped on ouf_onboarding.row_control_delivery(event_id) where state in ('BLOCKED','EXHAUSTED');
create index row_lot_stopped on ouf_onboarding.row_lot_delivery(event_id) where state in ('BLOCKED','EXHAUSTED');
