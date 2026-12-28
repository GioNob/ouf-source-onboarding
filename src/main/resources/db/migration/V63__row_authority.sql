-- Predecessor V62. V15 audit, V60 mapping, V61 check and withdrawal journal.
-- NULL on legacy decisions means unknown, never reconstruct a historical positive.
alter table ouf_onboarding.row_control_event
  add column config_revision bigint,
  add column grant_ref text,
  add column grant_revision bigint,
  add column withdrawal_head bigint,
  add column fresh_until timestamptz;
alter table ouf_onboarding.row_control_delivery
  add column session_no bigint not null default 0,
  add column prior_attempts bigint not null default 0,
  add column absent_at timestamptz,
  add column recovered boolean;

create table ouf_authorization.row_iam_revocation (
  event_id uuid primary key, grant_ref text not null, tenant_id text not null,
  source_id text not null, principal text not null, revision bigint not null check(revision>0),
  effective_at timestamptz not null, owner_id text not null,
  unique(tenant_id,source_id,principal,grant_ref,revision)
);
create trigger row_revocation_immutable before update or delete on ouf_authorization.row_iam_revocation
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

create function ouf_onboarding.row_withdrawal_head(t text,s text) returns bigint
language sql stable as $$
  select case when count(*)=coalesce(max(w.sequence),0) and coalesce(min(w.sequence),1)=1
      and count(*)=count(e.event_id) and count(*)=(select count(*) from ouf_onboarding.row_control_event
        where tenant_id=t and source_id=s and operation='WITHDRAW')
      then count(*) end
    from ouf_onboarding.row_mapping_withdrawal_outbox w
    left join ouf_onboarding.row_control_event e on e.event_id=w.event_id and e.operation='WITHDRAW'
      and (e.tenant_id,e.source_id,e.bundle_ref,e.sequence,e.version_id,e.effective_at)=
          (w.tenant_id,w.source_id,w.scope,w.sequence,w.version,w.effective_at)
    where w.tenant_id=t and w.source_id=s
$$;

-- Capacity is installed per source. Reserve the last slots for vetoes, never drop one.
create table ouf_onboarding.row_control_limits (
  tenant_id text not null,source_id text not null,primary key(tenant_id,source_id),
  capacity integer not null check(capacity>2),reserve integer not null check(reserve>0 and reserve<capacity),
  retention_hours integer not null check(retention_hours>0)
);

-- Dedicated U jobs have no fictitious I delivery and no V62 sequence.
create table ouf_onboarding.row_lot_command (
  event_id uuid primary key, tenant_id text not null, source_id text not null,
  bundle_ref text not null references ouf_onboarding.row_mapping_bundle(bundle_ref),
  operation text not null check(operation in ('INSTALL','DECISION')),
  intent_ref text not null, payload text not null, fresh_until timestamptz not null, scope_hash text,
  recorded_at timestamptz not null default clock_timestamp(),
  unique(tenant_id,source_id,operation,intent_ref)
);
create unique index row_install_scope on ouf_onboarding.row_lot_command(scope_hash) where operation='INSTALL';
-- One event namespace for receipts, incidents and HUMAN decisions across both queues.
create table ouf_onboarding.row_delivery_identity (event_id uuid primary key);
insert into ouf_onboarding.row_delivery_identity select event_id from ouf_onboarding.row_control_event;
create function ouf_onboarding.row_reserve_identity() returns trigger language plpgsql as $$
begin
  insert into ouf_onboarding.row_delivery_identity values(new.event_id);
  return new;
end $$;
create trigger row_control_identity after insert on ouf_onboarding.row_control_event
  for each row execute function ouf_onboarding.row_reserve_identity();
create trigger row_lot_identity after insert on ouf_onboarding.row_lot_command
  for each row execute function ouf_onboarding.row_reserve_identity();
create trigger row_lot_command_immutable before update or delete on ouf_onboarding.row_lot_command
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create table ouf_onboarding.row_lot_delivery (
  like ouf_onboarding.row_control_delivery including all,
  foreign key(event_id) references ouf_onboarding.row_lot_command,
  check(recipient='UDP')
);
create view ouf_onboarding.row_control_backlog as
  select e.tenant_id,e.source_id,e.event_id,e.operation,e.recorded_at,d.recipient,d.state,d.session_no,
    d.prior_attempts+d.attempts attempts,d.due_at,d.reason
  from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
  where d.state<>'ACK' and d.absent_at is null
  union all
  select e.tenant_id,e.source_id,e.event_id,e.operation,e.recorded_at,d.recipient,d.state,d.session_no,
    d.prior_attempts+d.attempts,d.due_at,d.reason
  from ouf_onboarding.row_lot_command e join ouf_onboarding.row_lot_delivery d using(event_id)
  where d.state<>'ACK' and d.absent_at is null;

create function ouf_onboarding.row_admit(t text,s text,slots integer) returns void language plpgsql as $$
declare lim ouf_onboarding.row_control_limits%rowtype;
begin
  select * into strict lim from ouf_onboarding.row_control_limits where tenant_id=t and source_id=s for update;
  if (select count(*)+slots>lim.capacity-lim.reserve
          or min(recorded_at)<clock_timestamp()-make_interval(hours=>lim.retention_hours)
      from ouf_onboarding.row_control_backlog where tenant_id=t and source_id=s)
  then raise exception 'ROW_CAPACITY'; end if;
end $$;

create function ouf_onboarding.row_freeze_control() returns trigger language plpgsql as $$
declare expiry timestamptz;
begin
  if new.operation='WITHDRAW' then return new; end if;
  -- A V62 writer has no proof deadline. Preserve its write as unproven.
  if new.allowed and new.fresh_until is null then return new; end if;
  perform 1 from ouf_onboarding.source where source_id=new.source_id for update;
  select (b.artifact::jsonb->>'configRevision')::bigint into strict new.config_revision
    from ouf_onboarding.row_mapping_bundle b where b.bundle_ref=new.bundle_ref
      and b.source_id=new.source_id and b.tenant_id=new.tenant_id;
  new.withdrawal_head:=ouf_onboarding.row_withdrawal_head(new.tenant_id,new.source_id);
  if new.allowed then
    select min((proof->>'expiresAt')::timestamptz) into expiry
      from ouf_onboarding.row_mapping_bundle b
      join ouf_onboarding.row_mapping_check c using(publication_id)
      join ouf_onboarding.managed_onboarding_review r on r.challenge_id=c.challenge_id and r.readiness_generation=c.generation
      cross join lateral jsonb_array_elements(c.archive::jsonb->'attestations') proof
      where b.bundle_ref=new.bundle_ref having count(*)=2 and count(distinct proof->>'consumer')=2;
    if new.fresh_until is null or expiry is null or new.withdrawal_head is null or new.config_revision is null
       or exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=new.bundle_ref)
    then raise exception 'ROW_PROOF_REQUIRED'; end if;
    new.fresh_until:=least(new.fresh_until,expiry,new.effective_at+interval '24 hours');
    if new.fresh_until<=clock_timestamp() then raise exception 'ROW_EXPIRED'; end if;
    perform ouf_onboarding.row_admit(new.tenant_id,new.source_id,2);
  else
    new.fresh_until:=new.effective_at;
  end if;
  return new;
end $$;
create trigger row_freeze_control before insert on ouf_onboarding.row_control_event
  for each row execute function ouf_onboarding.row_freeze_control();

-- A superseding verdict invalidates even a claim whose worker is already looking up an ACK.
create function ouf_onboarding.row_fence_prior() returns trigger language plpgsql as $$
begin
  update ouf_onboarding.row_control_delivery d set state='PAUSED',fence=null,reason='LOOKUP_REQUIRED'
    from ouf_onboarding.row_control_event e where d.event_id=e.event_id and d.state='SENDING'
      and e.tenant_id=new.tenant_id and e.source_id=new.source_id and e.allowed
      and (new.operation='WITHDRAW' or (e.stream=new.stream and e.producer=new.producer and e.sequence<new.sequence));
  return new;
end $$;
create trigger row_fence_prior after insert on ouf_onboarding.row_control_event
  for each row execute function ouf_onboarding.row_fence_prior();

create table ouf_onboarding.row_delivery_incident (
  event_id uuid not null,recipient text not null,primary key(event_id,recipient),
  opened_at timestamptz not null default clock_timestamp(),resolved_at timestamptz
);
create table ouf_onboarding.row_delivery_session (
  event_id uuid not null,recipient text not null,session_no bigint not null,
  primary key(event_id,recipient,session_no),foreign key(event_id,recipient) references ouf_onboarding.row_delivery_incident,
  actor text not null,reason text not null,decision_ref text not null unique,
  started_at timestamptz not null default clock_timestamp(),max_attempts integer not null default 128,
  max_hours integer not null default 24,prior_first_at timestamptz,prior_attempts integer not null,
  cumulative_attempts bigint not null
);
create trigger row_session_immutable before update or delete on ouf_onboarding.row_delivery_session
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create function ouf_onboarding.row_delivery_status() returns trigger language plpgsql as $$
begin
  if new.state='EXHAUSTED' then
    insert into ouf_onboarding.row_delivery_incident(event_id,recipient)
      values(new.event_id,new.recipient) on conflict do nothing;
  elsif new.state='ACK' or new.absent_at is not null then
    update ouf_onboarding.row_delivery_incident set resolved_at=clock_timestamp()
      where event_id=new.event_id and recipient=new.recipient and resolved_at is null;
  end if;
  return new;
end $$;
create trigger row_control_incident after update of state on ouf_onboarding.row_control_delivery
  for each row execute function ouf_onboarding.row_delivery_status();
create trigger row_lot_incident after update of state on ouf_onboarding.row_lot_delivery
  for each row execute function ouf_onboarding.row_delivery_status();
insert into ouf_onboarding.row_delivery_incident(event_id,recipient)
  select event_id,recipient from ouf_onboarding.row_control_delivery where state='EXHAUSTED';

-- Live at the instant of the query. A missing event or an incomplete stream never authorizes a send.
create view ouf_onboarding.row_live_decision as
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
    join ouf_authorization.active_policy_bundle ap on (ap.bundle_id,ap.version)=(a.bundle_id,a.bundle_version)
    where a.decision_id=e.event_id and a.allowed and a.decision_ref=e.decision_ref and ap.singleton_key
      and a.tenant_id=e.tenant_id and a.operation='READ' and a.capability_id='ouf.onboarding.configuration.read'
      and e.grant_ref is not null and e.grant_revision>0
      and e.stream=jsonb_build_array('MAPPING_READ',e.bundle_ref,a.service_principal_id)::text
      and not exists(select from ouf_authorization.row_iam_revocation r where
        (r.tenant_id,r.source_id,r.principal)=(e.tenant_id,e.source_id,a.service_principal_id))));

create view ouf_onboarding.row_unproven_control as
  select event_id,tenant_id,source_id,operation from ouf_onboarding.row_control_event
  where operation<>'WITHDRAW' and (config_revision is null or fresh_until is null or withdrawal_head is null);

create function ouf_onboarding.row_lot_ready(ref text,reader text) returns boolean language sql as $$
  select reader<>'' and count(distinct e.producer)=2
    from ouf_onboarding.row_live_decision e join ouf_onboarding.row_control_delivery d using(event_id)
    where e.bundle_ref=ref and d.recipient='UDP' and d.state='ACK'
      and (e.stream='PUBLISH:'||ref or e.stream=jsonb_build_array('MAPPING_READ',ref,reader)::text)
$$;

