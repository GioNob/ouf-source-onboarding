-- Additive. V61 is still the authoritative local deny list and source sequence.
create table ouf_onboarding.row_control_event (
  event_id uuid primary key,
  tenant_id text not null, source_id text not null, bundle_ref text not null,
  producer text not null check (producer in ('ONBOARDING','AUTHORIZATION')),
  operation text not null check (operation in ('WITHDRAW','PUBLISH','MAPPING_READ')),
  stream text not null, sequence bigint not null check (sequence > 0),
  version_id uuid not null, authority_version bigint, decision_ref text,
  allowed boolean not null, effective_at timestamptz not null,
  recorded_at timestamptz not null default clock_timestamp(),
  unique (tenant_id,source_id,producer,stream,sequence),
  check (case when operation='WITHDRAW' then
      not allowed and producer='ONBOARDING' and stream='WITHDRAW' and authority_version is null
      and decision_ref is null
    else authority_version is not null and authority_version>0 and decision_ref is not null
      and (operation='MAPPING_READ')=(producer='AUTHORIZATION') end)
);
create trigger row_control_immutable before update or delete on ouf_onboarding.row_control_event
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

create table ouf_onboarding.row_control_delivery (
  event_id uuid references ouf_onboarding.row_control_event,
  recipient text check (recipient in ('INGESTION_RUNTIME','UDP')),
  primary key(event_id,recipient),
  state text not null default 'READY' check (state in ('READY','SENDING','PAUSED','BLOCKED','EXHAUSTED','ACK')),
  attempts integer not null default 0 check (attempts between 0 and 128),
  first_at timestamptz, due_at timestamptz not null default clock_timestamp(),
  fence uuid, body_hash text, route_hash text, receipt_ref text, duplicate boolean, ack_at timestamptz,
  reason text,
  check ((state='ACK')=(ack_at is not null and receipt_ref is not null and duplicate is not null and body_hash is not null)),
  check ((state='SENDING')=(fence is not null))
);
create index row_delivery_due on ouf_onboarding.row_control_delivery(recipient,due_at)
  where state in ('READY','SENDING','PAUSED');

create function ouf_onboarding.row_control_fanout() returns trigger language plpgsql as $$
begin
  insert into ouf_onboarding.row_control_delivery(event_id,recipient)
    values (new.event_id,'INGESTION_RUNTIME'),(new.event_id,'UDP');
  return new;
end $$;
create trigger row_control_fanout after insert on ouf_onboarding.row_control_event
  for each row execute function ouf_onboarding.row_control_fanout();

create function ouf_onboarding.row_queue_withdrawal() returns trigger language plpgsql as $$
begin
  insert into ouf_onboarding.row_control_event
    (event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,sequence,version_id,allowed,effective_at)
  values (new.event_id,new.tenant_id,new.source_id,new.scope,'ONBOARDING','WITHDRAW','WITHDRAW',
          new.sequence,new.version,false,new.effective_at);
  return new;
end $$;
create trigger row_queue_withdrawal after insert on ouf_onboarding.row_mapping_withdrawal_outbox
  for each row execute function ouf_onboarding.row_queue_withdrawal();
create trigger row_withdrawal_immutable before update or delete on ouf_onboarding.row_mapping_withdrawal_outbox
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
insert into ouf_onboarding.row_control_event
  (event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,sequence,version_id,allowed,effective_at)
select event_id,tenant_id,source_id,scope,'ONBOARDING','WITHDRAW','WITHDRAW',sequence,version,false,effective_at
from ouf_onboarding.row_mapping_withdrawal_outbox;

-- Authorization emits only the actual workload decision on this exact mapping.
-- Lock the bundle, not the whole source. A repeated observation of the same
-- decision does not create another event. Policy version and sequence differ.
create function ouf_onboarding.row_read_decision(audit_id uuid, ref text, reader text, source_ref text)
returns void language plpgsql as $$
declare
  target ouf_onboarding.row_mapping_bundle%rowtype;
  verdict ouf_authorization.authorization_decision_audit%rowtype;
  prior ouf_onboarding.row_control_event%rowtype;
  channel text := jsonb_build_array('MAPPING_READ',ref,reader)::text;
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

create view ouf_onboarding.row_control_status as
select e.event_id,e.tenant_id,e.source_id,e.producer,e.operation,e.sequence,
  count(*) filter (where d.state='ACK')=2 as complete,
  extract(epoch from (min(d.first_at)-e.recorded_at))*1000 as outbox_ms,
  extract(epoch from (max(d.ack_at) filter(where d.recipient='INGESTION_RUNTIME')-e.effective_at))*1000 as ingestion_ms,
  extract(epoch from (max(d.ack_at) filter(where d.recipient='UDP')-e.effective_at))*1000 as udp_ms
from ouf_onboarding.row_control_event e left join ouf_onboarding.row_control_delivery d using(event_id)
group by e.event_id;
