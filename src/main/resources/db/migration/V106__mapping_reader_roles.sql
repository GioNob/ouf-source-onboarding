-- Coordinated format change. The existing unique stream index serializes both clients.
-- Decisions already recorded under a client name stay as history, unchanged: nothing reads or renews them.
create function ouf_onboarding.row_read_stream(ref text, reader_role text)
returns text language plpgsql immutable strict as $$
begin
  if reader_role not in ('INGESTION_RUNTIME','UDP') then
    raise exception 'ROW_READER_ROLE';
  end if;
  return jsonb_build_array('MAPPING_READ',ref,reader_role)::text;
end $$;

create function ouf_onboarding.row_read_role(ref text, channel text)
returns text language sql immutable strict as $$
  select case channel
    when ouf_onboarding.row_read_stream(ref,'INGESTION_RUNTIME') then 'INGESTION_RUNTIME'
    when ouf_onboarding.row_read_stream(ref,'UDP') then 'UDP'
  end
$$;

alter table ouf_onboarding.row_control_event add constraint row_read_role_required
  check (operation<>'MAPPING_READ' or ouf_onboarding.row_read_role(bundle_ref,stream) is not null) not valid;

-- Keep the scope of a verified veto even when its client no longer serves this role.
alter table ouf_authorization.row_iam_revocation add column reader_role text
  check (reader_role in ('UDP','INGESTION_RUNTIME'));

drop function ouf_onboarding.row_read_decision(uuid,text,text,text);
create function ouf_onboarding.row_read_decision(audit_id uuid, ref text, reader text, source_ref text, reader_role text)
returns void language plpgsql as $$
declare
  target ouf_onboarding.row_mapping_bundle%rowtype;
  verdict ouf_authorization.authorization_decision_audit%rowtype;
  prior ouf_onboarding.row_control_event%rowtype;
  channel text := ouf_onboarding.row_read_stream(ref,reader_role);
  version_ref uuid;
begin
  select * into strict verdict from ouf_authorization.authorization_decision_audit
    where decision_id=audit_id and operation='READ' and capability_id='ouf.onboarding.configuration.read'
      and service_principal_id=reader;
  select * into strict target from ouf_onboarding.row_mapping_bundle
    where bundle_ref=ref and tenant_id=verdict.tenant_id and source_id=source_ref for update;
  select onboarding_version_id into strict version_ref from ouf_onboarding.published_configuration
    where publication_id=target.publication_id;
  select * into prior from ouf_onboarding.row_control_event
    where producer='AUTHORIZATION' and tenant_id=target.tenant_id and source_id=target.source_id and stream=channel
    order by sequence desc limit 1;
  if found and prior.allowed=verdict.allowed and prior.decision_ref=verdict.decision_ref
    and exists(select from ouf_authorization.authorization_decision_audit a where a.decision_id=prior.event_id
      and (a.bundle_id,a.bundle_version)=(verdict.bundle_id,verdict.bundle_version)) then return; end if;
  insert into ouf_onboarding.row_control_event
    (event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,sequence,version_id,
     authority_version,decision_ref,allowed,effective_at)
  values (audit_id,target.tenant_id,target.source_id,ref,'AUTHORIZATION','MAPPING_READ',channel,
          coalesce(prior.sequence,0)+1,version_ref,coalesce(prior.authority_version,0)+1,
          verdict.decision_ref,verdict.allowed,verdict.decided_at);
end $$;

-- One initial decision per role, plus its latest renewal (including one in flight).
-- A new policy can confirm the original deadline, never extend it.
create view ouf_onboarding.row_pending_read_confirmation as
select e.event_id,e.tenant_id,e.source_id,e.bundle_ref,e.grant_ref,e.fresh_until,e.renewal,
       ouf_onboarding.row_read_role(e.bundle_ref,e.stream) reader_role
from ouf_onboarding.row_control_event e
join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id and a.allowed
join ouf_authorization.active_policy_bundle p on p.singleton_key
where e.operation='MAPPING_READ' and e.allowed and not e.closing and e.fresh_until>clock_timestamp()
  and ouf_onboarding.row_read_role(e.bundle_ref,e.stream) is not null
  and (a.bundle_id,a.bundle_version)<>(p.bundle_id,p.version)
  and not exists(select from ouf_onboarding.csv_read_confirmation c where c.event_id=e.event_id
    and (c.bundle_id,c.bundle_version)=(p.bundle_id,p.version))
  and not exists(select from ouf_onboarding.row_control_event n where n.stream=e.stream
    and n.tenant_id=e.tenant_id and n.source_id=e.source_id and n.producer=e.producer and n.sequence>e.sequence
    and (e.renewal or not n.renewal))
  and not exists(select from ouf_authorization.row_iam_revocation r where r.tenant_id=e.tenant_id
    and r.source_id=e.source_id and r.closes);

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
       (n.tenant_id,n.source_id,n.producer,n.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
         and (e.renewal or not n.renewal))
  and (e.producer='ONBOARDING' or exists(
    select from ouf_authorization.authorization_decision_audit a
    join ouf_authorization.active_policy_bundle ap on ap.singleton_key
      and ((ap.bundle_id,ap.version)=(a.bundle_id,a.bundle_version) or exists(
        select from ouf_onboarding.csv_read_confirmation c where c.event_id=e.event_id
          and (c.bundle_id,c.bundle_version)=(ap.bundle_id,ap.version)))
    where a.decision_id=e.event_id and a.allowed and a.decision_ref=e.decision_ref
      and a.tenant_id=e.tenant_id and a.operation='READ' and a.capability_id='ouf.onboarding.configuration.read'
      and e.grant_ref is not null and e.grant_revision>0
      and a.service_principal_id is not null
      and not exists(select from ouf_authorization.row_iam_revocation r where
        (r.tenant_id,r.source_id)=(e.tenant_id,e.source_id)
        and r.closes and (starts_with(e.grant_ref,'csv-execution-v2:') or r.reader_role is null
          or r.reader_role=ouf_onboarding.row_read_role(e.bundle_ref,e.stream)))));

create or replace function ouf_onboarding.row_lot_ready(ref text,reader text) returns boolean language sql as $$
  select reader='UDP' and count(distinct e.producer)=2
    from ouf_onboarding.row_live_decision e join ouf_onboarding.row_control_delivery d using(event_id)
    where e.bundle_ref=ref and d.recipient='UDP' and d.state='ACK'
      and (e.stream='PUBLISH:'||ref or e.stream=ouf_onboarding.row_read_stream(ref,'UDP'))
$$;
