-- D-212. One durable intent per approved source revision. Only the head can send positive controls.
create table ouf_onboarding.row_install_intent (
  publication_id uuid primary key references ouf_onboarding.row_periodic_preflight,
  tenant_id text not null, source_id text not null, revision bigint not null check(revision>0),
  lock_version bigint not null, installed_at timestamptz,
  closed_reason text check(closed_reason in ('REFUSED','REVOKED','EXPIRED','SUPERSEDED')),
  closed_at timestamptz, warned_at timestamptz,
  check ((closed_at is null)=(closed_reason is null) and (closed_at is null or installed_at is null)),
  unique(tenant_id,source_id,revision)
);
create trigger row_install_final before update on ouf_onboarding.row_install_intent
  for each row when (old.installed_at is not null or old.closed_at is not null
    and (old.warned_at is not null or new.warned_at is null or
      (old.publication_id,old.tenant_id,old.source_id,old.revision,old.lock_version,old.closed_at,old.closed_reason)
      is distinct from
      (new.publication_id,new.tenant_id,new.source_id,new.revision,new.lock_version,new.closed_at,new.closed_reason)))
  execute function ouf_onboarding.reject_api_unit_mutation();
create trigger row_install_keep before delete on ouf_onboarding.row_install_intent
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Closing authority and releasing the source are separate. A lease may have sent
-- even when no response survived. A positive receipt requires the normal withdrawal.
create view ouf_onboarding.row_install_drain as
select b.publication_id,b.bundle_ref,w.event_id withdrawal_id,
  exists(select from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
    where j.bundle_ref=b.bundle_ref and j.operation='INSTALL' and d.absent_at is null
      and d.state<>'ACK' and (d.state='SENDING' or d.body_hash is not null)
      and not (d.state='BLOCKED' and d.reason is not distinct from 'INVALID')) uncertain,
  exists(select from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
    where j.bundle_ref=b.bundle_ref and j.operation='INSTALL' and d.state='ACK') accepted
from ouf_onboarding.row_install_intent i join ouf_onboarding.row_mapping_bundle b using(publication_id,tenant_id,source_id)
left join ouf_onboarding.row_mapping_withdrawal_outbox w on w.scope=b.bundle_ref
where i.installed_at is null;

create view ouf_onboarding.row_install_pending as
select i.*,exists(select from ouf_onboarding.row_install_intent newer
  where newer.tenant_id=i.tenant_id and newer.source_id=i.source_id and newer.revision>i.revision) has_successor,
  not exists(select from ouf_onboarding.row_install_intent earlier
  where earlier.tenant_id=i.tenant_id and earlier.source_id=i.source_id
    and earlier.revision<i.revision and earlier.installed_at is null
    and (earlier.closed_at is null or exists(select from ouf_onboarding.row_install_drain x
      where x.publication_id=earlier.publication_id and (x.uncertain or
        (x.accepted or x.withdrawal_id is not null) and (select count(*) from ouf_onboarding.row_control_delivery d
          where d.event_id=x.withdrawal_id and d.state='ACK')<>2)))) is_head
from ouf_onboarding.row_install_intent i where i.installed_at is null and i.closed_at is null;

-- A preflight frozen while an older INSTALL was outstanding can lag its
-- withdrawal. Only advance over verified withdrawals of earlier revisions,
-- before any grant, with the original approval and a fresh preflight ACK.
create function ouf_onboarding.row_install_advance(pub uuid,prior_head bigint,next_head bigint)
returns boolean language sql stable as $$
  select exists(select from ouf_onboarding.row_install_pending i
    where i.publication_id=pub and i.is_head and prior_head>=0 and next_head>prior_head
      and next_head=ouf_onboarding.row_withdrawal_head(i.tenant_id,i.source_id)
      and not exists(select from ouf_onboarding.row_periodic_slot where publication_id=pub)
      and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox w
        where w.tenant_id=i.tenant_id and w.source_id=i.source_id and w.sequence>prior_head
          and (not exists(select from ouf_onboarding.row_mapping_bundle b
            join ouf_onboarding.row_install_intent earlier using(publication_id,tenant_id,source_id)
            where b.bundle_ref=w.scope and earlier.tenant_id=i.tenant_id and earlier.source_id=i.source_id
              and earlier.revision<i.revision and (earlier.closed_at is not null or earlier.installed_at is not null))
            or (select count(*) from ouf_onboarding.row_control_delivery d
              where d.event_id=w.event_id and d.state='ACK')<>2)))
$$;

-- A local refusal or an abandoned unsent job is evidence, not outstanding work.
-- Otherwise V63 retention rejects every subsequent admission after a day.
create or replace view ouf_onboarding.row_control_backlog as
  select e.tenant_id,e.source_id,e.event_id,e.operation,e.recorded_at,d.recipient,d.state,d.session_no,
    d.prior_attempts+d.attempts attempts,d.due_at,d.reason
  from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
  where d.state<>'ACK' and d.absent_at is null and not (e.allowed and exists(
    select from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.row_install_intent i using(publication_id)
    where b.bundle_ref=e.bundle_ref and i.closed_at is not null and d.state='BLOCKED' and d.reason='INVALID'))
  union all
  select e.tenant_id,e.source_id,e.event_id,e.operation,e.recorded_at,d.recipient,d.state,d.session_no,
    d.prior_attempts+d.attempts,d.due_at,d.reason
  from ouf_onboarding.row_lot_command e join ouf_onboarding.row_lot_delivery d using(event_id)
  where d.state<>'ACK' and d.absent_at is null and not (e.operation='INSTALL' and exists(
    select from ouf_onboarding.row_install_drain x join ouf_onboarding.row_install_intent i using(publication_id)
    where x.bundle_ref=e.bundle_ref and i.closed_at is not null and not x.uncertain));

-- The threshold is a single notification per approval, including replacement events.
create function ouf_onboarding.row_install_warning() returns trigger language plpgsql as $$
declare ref text;
begin
  if tg_table_name='row_lot_delivery' then
    select bundle_ref into ref from ouf_onboarding.row_lot_command where event_id=new.event_id and operation='INSTALL';
  else
    select bundle_ref into ref from ouf_onboarding.row_control_event where event_id=new.event_id and allowed;
  end if;
  update ouf_onboarding.row_install_intent i set warned_at=clock_timestamp()
    from ouf_onboarding.row_mapping_bundle b where b.publication_id=i.publication_id and b.bundle_ref=ref
      and i.installed_at is null and i.warned_at is null;
  if found then
    insert into ouf_onboarding.row_delivery_incident(event_id,recipient)
      values(new.event_id,new.recipient) on conflict do nothing;
  end if;
  return new;
end $$;
create trigger row_install_warning after update of state on ouf_onboarding.row_lot_delivery
  for each row when (new.state='PAUSED' and (new.attempts>=128 or new.first_at+interval '24 hours'<=clock_timestamp()))
  execute function ouf_onboarding.row_install_warning();
create trigger row_install_warning after update of state on ouf_onboarding.row_control_delivery
  for each row when (new.state='PAUSED' and (new.attempts>=128 or new.first_at+interval '24 hours'<=clock_timestamp()))
  execute function ouf_onboarding.row_install_warning();

-- V115. A staged publication can supply control evidence without being scheduled.
create or replace view ouf_onboarding.row_periodic_lifecycle as
select facts.*,case
  when withdrawal_id is not null and (select count(*)=2 from ouf_onboarding.row_control_delivery d
      where d.event_id=withdrawal_id and d.state='ACK') then 'WITHDRAWN'
  -- Two receipts of one lot disagree: no further lot, and a person has to look. What was approved stays visible.
  when closed is not null and exists(select from ouf_onboarding.row_install_drain x
    where x.publication_id=facts.publication_id and (x.uncertain or not x.accepted and x.withdrawal_id is null))
    then 'CLOSED'
  when closed<>'CONFLICT' then 'WITHDRAWING'
  when closed is not null or waiting then 'WAITING'
  else 'ACTIVE' end state
from (
  select f.publication_id,f.tenant_id,f.source_id,f.scope_hash,b.bundle_ref,k.receipt_id,p.onboarding_version_id,
    d.consent_until,c.archive,w.event_id withdrawal_id,(v.state='ACTIVE' or pending.publication_id is not null) activated,
    (select i.installation from ouf_onboarding.row_periodic_preflight_issue i
      where i.publication_id=f.publication_id order by i.sequence_no desc limit 1) installation,
    (v.state='APPROVED' or r.renew_since is not null or r.preflight_at is not null or r.check_at is not null
      or not exists(select from ouf_authorization.active_policy_bundle where singleton_key)
      or exists(select from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
        where e.bundle_ref=b.bundle_ref and d.state='PAUSED' and d.absent_at is null)
      or r.udp_since is not null or r.proof_since is not null) waiting,
    case
      when intent.closed_reason is not null then intent.closed_reason
      when d.consent_until<=clock_timestamp() then 'CONSENT_EXPIRED'
      when s.status='DISABLED' or v.state='REVOKED' or k.decision is distinct from 'CONFIRMED'
        or a.status<>'CONFIRMED' then 'REVOKED'
      when (not p.active and pending.publication_id is null) or v.state not in ('APPROVED','ACTIVE') or exists(select from ouf_onboarding.row_model_history m
        join ouf_onboarding.row_model_history newer using(tenant_id,analysis_id)
        where m.tenant_id=b.tenant_id and m.analysis_id=b.analysis_id
          and m.event_id::text=c.decision_id and newer.version>m.version) then 'SUPERSEDED'
      -- A refusal comes first: a conflict must not hide it.
      else coalesce(ouf_onboarding.row_periodic_refusal(f.tenant_id,f.source_id,b.bundle_ref,f.scope_hash),
        case when exists(select from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_lot_conflict using(lot_key)
          where o.bundle_ref=b.bundle_ref) then 'CONFLICT' end)
    end closed
  from ouf_onboarding.row_periodic_preflight f
  join ouf_onboarding.row_mapping_bundle b using(publication_id,tenant_id,source_id)
  join ouf_onboarding.published_configuration p using(publication_id,source_id)
  join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
  join ouf_onboarding.api_conversation_cadence k on k.publication_id=f.publication_id
  join ouf_onboarding.source s on s.source_id=f.source_id
  join ouf_onboarding.row_mapping_check c on c.publication_id=f.publication_id
  join ouf_onboarding.managed_onboarding_review q on q.challenge_id=c.challenge_id
    and q.readiness_generation=c.generation and q.onboarding_version_id=p.onboarding_version_id
  join ouf_onboarding.approval_challenge a on a.challenge_id=c.challenge_id
  join ouf_onboarding.approval_decision d on d.challenge_id=a.challenge_id and d.decision='APPROVE'
  left join ouf_onboarding.row_install_intent intent on intent.publication_id=f.publication_id
  left join ouf_onboarding.row_install_pending pending on pending.publication_id=f.publication_id
  left join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
  left join ouf_onboarding.row_mapping_withdrawal_outbox w on w.scope=b.bundle_ref
) facts;

create or replace view ouf_onboarding.row_periodic_stopped as
select bundle_ref,publication_id from ouf_onboarding.row_periodic_lifecycle
where state in ('CLOSED','WITHDRAWING','WITHDRAWN');

-- V116. Keep CSV preparation and its authority checks.
create or replace view ouf_onboarding.row_live_decision as
select e.* from ouf_onboarding.row_control_event e
join ouf_onboarding.row_mapping_bundle b on b.bundle_ref=e.bundle_ref
  and b.tenant_id=e.tenant_id and b.source_id=e.source_id
join ouf_onboarding.published_configuration p using(publication_id)
join ouf_onboarding.source s on s.source_id=e.source_id
join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
where e.allowed and p.source_id=e.source_id and s.status<>'DISABLED'
  and v.onboarding_version_id=e.version_id and ((v.state='ACTIVE' and (p.active or ouf_onboarding.csv_preparing(p.publication_id)))
    or (v.state='APPROVED' and exists(select from ouf_onboarding.row_install_pending i
      where i.publication_id=p.publication_id and i.is_head and i.lock_version=v.lock_version)))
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
-- Only a verified ACK of the last event in the replacement chain permits activation.
create view ouf_onboarding.row_install_status as
select i.publication_id,p.onboarding_version_id,i.source_id,i.is_head,j.event_id,j.payload,d.body_hash,
  case when l.closed='CONSENT_EXPIRED' then 'EXPIRED'
    when l.closed='VETO' then 'REFUSED'
    when l.closed='SUPERSEDED' then 'SUPERSEDED'
    when l.closed is not null or l.publication_id is null then 'REVOKED'
    when d.reason='INVALID' or exists(select from ouf_onboarding.row_control_event e
      join ouf_onboarding.row_control_delivery a using(event_id)
      where e.bundle_ref=l.bundle_ref and a.reason='INVALID' and e.allowed) then 'REFUSED'
    when i.has_successor and d.body_hash is null and d.state is distinct from 'SENDING' then 'SUPERSEDED'
    when i.is_head and d.state='ACK' and d.receipt_ref is not null and d.ack_at is not null
      and ouf_onboarding.row_lot_ready(l.bundle_ref,'UDP') and l.installation is not null
      and not exists(select from ouf_authorization.row_iam_revocation r
        where r.tenant_id=i.tenant_id and r.source_id=i.source_id and r.closes)
      and exists(select from ouf_onboarding.api_conversation_cadence k
        join ouf_onboarding.api_conversation c using(practice_id)
        where k.publication_id=p.publication_id and c.credential_state='BINDING_AVAILABLE'
          and k.receipt_id=l.receipt_id and c.binding_ref=p.bundle->>'bindingRef')
      and exists(select from ouf_onboarding.onboarding_version v where v.onboarding_version_id=p.onboarding_version_id
        and v.state='APPROVED' and v.lock_version=i.lock_version and v.configuration_hash=p.bundle->>'configurationHash')
      then 'ACK' when i.warned_at is not null or d.state='EXHAUSTED' then 'EXHAUSTED'
    else 'WAITING' end install_state
from ouf_onboarding.row_install_pending i
join ouf_onboarding.published_configuration p using(publication_id,source_id)
left join ouf_onboarding.row_periodic_lifecycle l using(publication_id,source_id,tenant_id)
left join ouf_onboarding.row_lot_command j on j.bundle_ref=l.bundle_ref and j.operation='INSTALL'
  and not exists(select from ouf_onboarding.row_lot_command n where n.replaces=j.event_id)
left join ouf_onboarding.row_lot_delivery d on d.event_id=j.event_id and d.recipient='UDP'
union all
select i.publication_id,p.onboarding_version_id,i.source_id,false,null::uuid,null::text,null::text,i.closed_reason
from ouf_onboarding.row_install_intent i join ouf_onboarding.published_configuration p using(publication_id,source_id)
where i.closed_at is not null;

-- A new CHECK after ABSENT changes the wire event, never the budget of this approval.
create function ouf_onboarding.row_install_budget() returns trigger language plpgsql as $$
declare previous record;
begin
  select d.attempts,d.first_at into previous
    from ouf_onboarding.row_lot_command j
    join ouf_onboarding.row_lot_delivery d on d.event_id=j.replaces
    join ouf_onboarding.row_mapping_bundle b on b.bundle_ref=j.bundle_ref
    join ouf_onboarding.row_install_pending i on i.publication_id=b.publication_id
    where j.event_id=new.event_id and j.operation='INSTALL' and d.absent_at is not null;
  if found then
    new.attempts:=previous.attempts;
    new.first_at:=previous.first_at;
  end if;
  return new;
end $$;
create trigger row_install_budget before insert on ouf_onboarding.row_lot_delivery
  for each row execute function ouf_onboarding.row_install_budget();

-- V115 diagnostics also cover a source awaiting its first INSTALL.
create or replace view ouf_onboarding.row_periodic_pauses as
select f.tenant_id,f.source_id,f.publication_id,w.*,
  (coalesce(w.reason='CONFIGURATION',false) or w.attempts>=128 or w.first_at+interval '24 hours'<=clock_timestamp()) alert
from ouf_onboarding.row_periodic_preflight f left join ouf_onboarding.row_periodic_renewal r using(publication_id)
join ouf_onboarding.published_configuration p using(publication_id,source_id)
join ouf_onboarding.source s using(source_id)
cross join lateral (values
  ('RENEW',r.renew_since,r.renew_failures,r.renew_at,null::text),
  ('PREFLIGHT',r.preflight_since,r.preflight_failures,r.preflight_at,r.preflight_reason),
  ('CHECK',r.check_since,r.check_failures,r.check_at,null::text),
  ('UDP_CHECK',r.udp_since,r.udp_failures,r.udp_at,null::text),
  ('ATTEST',r.proof_since,r.proof_failures,r.proof_at,r.proof_reason)
  union all
  select 'INSTALL',d.first_at,d.attempts,d.due_at,d.reason
    from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
    where j.scope_hash=f.scope_hash and j.operation='INSTALL' and d.absent_at is null and d.state<>'ACK'
  union all
  select e.operation||'/'||d.recipient,d.first_at,d.attempts,d.due_at,d.reason
    from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.row_control_event e using(bundle_ref)
    join ouf_onboarding.row_control_delivery d using(event_id)
    where b.publication_id=f.publication_id and e.allowed and d.absent_at is null and d.state<>'ACK'
) w(operation,first_at,attempts,due_at,reason)
where w.first_at is not null and w.due_at is not null and (p.active or exists(
  select from ouf_onboarding.row_install_pending i where i.publication_id=p.publication_id)) and s.status<>'DISABLED'
  and not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=f.publication_id);
