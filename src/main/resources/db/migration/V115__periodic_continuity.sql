-- Each issue keeps the installed route that authorized it. The original candidate never changes.
alter table ouf_onboarding.row_periodic_preflight_issue add column binding_hash text, add column fetch_scope text,
  add column installation bigint not null default 1 check(installation>0);

alter table ouf_onboarding.row_periodic_renewal
  add column renew_since timestamptz,
  add column preflight_since timestamptz,
  add column preflight_reason text,
  add column check_since timestamptz,
  add column udp_at timestamptz,
  add column udp_since timestamptz,
  add column udp_failures integer not null default 0,
  add column proof_at timestamptz,
  add column proof_since timestamptz,
  add column proof_failures integer not null default 0,
  add column proof_reason text;

create index periodic_udp_due on ouf_onboarding.row_periodic_renewal(udp_at,publication_id)
  where check_at is null and preflight_at is null and vetoed_at is null;
create index periodic_renew_due on ouf_onboarding.row_periodic_renewal(renew_at nulls first,publication_id)
  where vetoed_at is null;
create index periodic_denials on ouf_onboarding.row_control_event(tenant_id,source_id,bundle_ref) where not allowed;
create index periodic_revoked on ouf_authorization.row_iam_revocation(tenant_id,source_id) where closes;
-- The archive never changes, and it is long: its decision is read once, not at every look at a publication.
alter table ouf_onboarding.row_mapping_check add column decision_id text
  generated always as (archive::jsonb#>>'{thsApproval,decisionId}') stored;
create index periodic_check_generation on ouf_onboarding.row_mapping_check(publication_id,challenge_id,generation);

-- A fresh pair can precede both MAPPING_READ streams. It does not assert an earlier decision.
create table ouf_onboarding.row_periodic_initial (
  preflight_hash text primary key references ouf_onboarding.row_periodic_ack,
  proofs text not null, valid_until timestamptz not null
);
create trigger row_periodic_initial_immutable before update or delete on ouf_onboarding.row_periodic_initial
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- The first published slot fixes the partition for all successors (RowPeriodicSlot.advance).
-- Until then a refused HEAD blocks only that exact query. INSTALLED identifies the immutable candidate.
alter table ouf_onboarding.row_periodic_slot add column head_query_hash text not null
  check (head_query_hash ~ '^sha256:[0-9a-f]{64}$');

-- Unlike freshness, a recorded refusal survives the end of the day.
create function ouf_onboarding.row_periodic_refusal(t text,s text,ref text,h text)
returns text language sql stable as $$
  select case
    when exists(select from ouf_authorization.row_iam_revocation where tenant_id=t and source_id=s and closes)
      or exists(select from ouf_onboarding.row_control_event
          where tenant_id=t and source_id=s and bundle_ref=ref and not allowed and operation<>'WITHDRAW') then 'REVOKED'
    when exists(select from ouf_onboarding.row_periodic_veto v
          where v.tenant_id=t and v.source_id=s and v.scope_hash=h
            and (v.operation='INSTALLED' or exists(select from ouf_onboarding.row_periodic_slot k
              where k.scope_hash=h and k.generation=1 and k.head_query_hash=v.query_hash)))
      or exists(select from ouf_onboarding.row_periodic_renewal r
          join ouf_onboarding.row_mapping_bundle b using(publication_id)
          where b.bundle_ref=ref and r.vetoed_at is not null) then 'VETO'
    when exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=ref) then 'REVOKED'
  end
$$;

-- One source of truth for the worker, admission and delivery. A clock transition cannot wait for IAM.
create view ouf_onboarding.row_periodic_lifecycle as
select facts.*,case
  when withdrawal_id is not null and (select count(*)=2 from ouf_onboarding.row_control_delivery d
      where d.event_id=withdrawal_id and d.state='ACK') then 'WITHDRAWN'
  -- Two receipts of one lot disagree: no further lot, and a person has to look. What was approved stays visible.
  when closed<>'CONFLICT' then 'WITHDRAWING'
  when closed is not null or waiting then 'WAITING'
  else 'ACTIVE' end state
from (
  select f.publication_id,f.tenant_id,f.source_id,f.scope_hash,b.bundle_ref,k.receipt_id,p.onboarding_version_id,
    d.consent_until,c.archive,w.event_id withdrawal_id,v.state='ACTIVE' activated,
    (select i.installation from ouf_onboarding.row_periodic_preflight_issue i
      where i.publication_id=f.publication_id order by i.sequence_no desc limit 1) installation,
    (v.state='APPROVED' or r.renew_since is not null or r.preflight_at is not null or r.check_at is not null
      or not exists(select from ouf_authorization.active_policy_bundle where singleton_key)
      or exists(select from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
        where e.bundle_ref=b.bundle_ref and d.state='PAUSED' and d.absent_at is null)
      or r.udp_since is not null or r.proof_since is not null) waiting,
    case
      when d.consent_until<=clock_timestamp() then 'CONSENT_EXPIRED'
      when s.status='DISABLED' or v.state='REVOKED' or k.decision is distinct from 'CONFIRMED'
        or a.status<>'CONFIRMED' then 'REVOKED'
      when not p.active or v.state not in ('APPROVED','ACTIVE') or exists(select from ouf_onboarding.row_model_history m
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
  left join ouf_onboarding.row_periodic_renewal r on r.publication_id=f.publication_id
  left join ouf_onboarding.row_mapping_withdrawal_outbox w on w.scope=b.bundle_ref
) facts;

create view ouf_onboarding.row_periodic_stopped as
select bundle_ref,publication_id from ouf_onboarding.row_periodic_lifecycle where state in ('WITHDRAWING','WITHDRAWN');

create function ouf_onboarding.row_periodic_missing_reader(ref text) returns boolean language sql stable as $$
  select exists(select from (values ('INGESTION_RUNTIME'),('UDP')) roles(role)
    where not exists(select from ouf_onboarding.row_control_event e
      where e.bundle_ref=ref and e.stream=ouf_onboarding.row_read_stream(ref,roles.role)))
$$;

-- ABSENT is terminal per recipient. Even a policy confirmation cannot make the delivery eligible again.
create function ouf_onboarding.row_periodic_keep_absence() returns trigger language plpgsql as $tag$
begin
  if exists(select from ouf_onboarding.row_control_event e
      join ouf_onboarding.row_mapping_bundle b using(bundle_ref)
      join ouf_onboarding.row_periodic_preflight f using(publication_id)
      where e.event_id=old.event_id) then raise exception 'ROW_NUMBER_RELEASED'; end if;
  return new;
end $tag$;
create trigger row_periodic_keep_absence before update on ouf_onboarding.row_control_delivery
  for each row when (old.absent_at is not null and (new.absent_at is distinct from old.absent_at or new.state<>'BLOCKED'))
  execute function ouf_onboarding.row_periodic_keep_absence();

-- Only the two periodic streams projected into a grant are mirrored. CSV renewals stay UDP-only.
create or replace function ouf_onboarding.row_control_fanout() returns trigger language plpgsql as $$
begin
  insert into ouf_onboarding.row_control_delivery(event_id,recipient) values (new.event_id,'UDP');
  if not new.renewal or (
      (new.operation='PUBLISH' or new.stream=ouf_onboarding.row_read_stream(new.bundle_ref,'INGESTION_RUNTIME'))
      and exists(select from ouf_onboarding.row_mapping_bundle b
        join ouf_onboarding.row_periodic_preflight f using(publication_id,tenant_id,source_id)
        where b.bundle_ref=new.bundle_ref)) then
    insert into ouf_onboarding.row_control_delivery(event_id,recipient) values (new.event_id,'INGESTION_RUNTIME');
  end if;
  return new;
end $$;

-- ABSENT is a statement by one recipient only. Freeze each recipient's next number independently.
alter table ouf_onboarding.row_control_event add column ingestion_sequence bigint;

-- Never fall back to yesterday's still-live initial event while its successor is in flight.
create view ouf_onboarding.row_periodic_confirmed as
select e.* from ouf_onboarding.row_live_decision e
join ouf_onboarding.row_control_delivery u on u.event_id=e.event_id and u.recipient='UDP' and u.state='ACK'
where (e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'UDP') or exists(
    select from ouf_onboarding.row_control_delivery i where i.event_id=e.event_id
      and i.recipient='INGESTION_RUNTIME' and i.state='ACK'))
  and not exists(select from ouf_onboarding.row_control_event n
    where (n.tenant_id,n.source_id,n.producer,n.stream)=(e.tenant_id,e.source_id,e.producer,e.stream)
      and n.sequence>e.sequence);

-- A new observation for one request (or one replacement INSTALL), pinned to an acknowledged reservation.
create table ouf_onboarding.row_periodic_attestation (
  id uuid primary key default gen_random_uuid(),
  publication_id uuid not null references ouf_onboarding.row_periodic_preflight,
  request_hash text not null,
  preflight_hash text not null references ouf_onboarding.row_periodic_ack,
  proofs text not null,
  publish_id uuid not null references ouf_onboarding.row_control_event,
  ingestion_id uuid references ouf_onboarding.row_control_event,
  udp_id uuid not null references ouf_onboarding.row_control_event,
  valid_until timestamptz not null,
  recorded_at timestamptz not null default clock_timestamp()
);
create index row_periodic_attestation_lookup on ouf_onboarding.row_periodic_attestation
  (publication_id,request_hash,preflight_hash,recorded_at desc);
create trigger row_periodic_attestation_immutable before update or delete on ouf_onboarding.row_periodic_attestation
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Like csv_visibility_pauses, a live diagnostic. Success clears the signal, never the evidence.
create view ouf_onboarding.row_periodic_pauses as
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
where w.first_at is not null and w.due_at is not null and p.active and s.status<>'DISABLED'
  and not exists(select from ouf_onboarding.row_periodic_stopped z where z.publication_id=f.publication_id);

-- V83: preserve the CSV branch. A periodic successor also requires a negative lookup, a fresh pair and the same approval.
create or replace function ouf_onboarding.csv_install_successor() returns trigger language plpgsql as $$
begin
  if new.replaces is not null and not exists(
    select from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
    join ouf_onboarding.csv_execution x on x.scope_hash=j.scope_hash
    where j.event_id=new.replaces and j.operation='INSTALL' and new.operation='INSTALL'
      and (j.tenant_id,j.source_id,j.bundle_ref,j.scope_hash)=(new.tenant_id,new.source_id,new.bundle_ref,new.scope_hash)
      and d.state='BLOCKED' and d.absent_at is not null and j.fresh_until<=clock_timestamp()
      and x.incident is null and x.reissue='CHECKING' and x.phase in ('PUBLISHED','INSTALLING')
      and new.payload::jsonb#>'{candidate,evidence,attestations}'=x.proofs::jsonb->'items'
      and (new.payload::jsonb->'candidate')#-'{evidence,attestations}'=x.candidate::jsonb
    union all
    select from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
    join ouf_onboarding.row_periodic_preflight f using(scope_hash,tenant_id,source_id)
    join ouf_onboarding.row_periodic_attestation a using(publication_id)
    where j.event_id=new.replaces and j.operation='INSTALL' and new.operation='INSTALL'
      and (j.tenant_id,j.source_id,j.bundle_ref,j.scope_hash)=(new.tenant_id,new.source_id,new.bundle_ref,new.scope_hash)
      and d.state='BLOCKED' and d.absent_at is not null and j.fresh_until<=clock_timestamp()
      and a.id=new.event_id and a.ingestion_id is null and a.valid_until>=new.fresh_until and new.fresh_until>clock_timestamp()
      and new.payload::jsonb#>'{candidate,evidence,attestations}'=a.proofs::jsonb
      and (new.payload::jsonb->'candidate')#-'{evidence,attestations}'=f.candidate::jsonb
  ) then raise exception 'CSV_INSTALL_NOT_RECONCILED'; end if;
  return new;
end $$;

-- V107, plus: a separate number for Ingestion, and periodic publications may renew before the INSTALL receipt.
create or replace function ouf_onboarding.row_freeze_control() returns trigger language plpgsql as $$
declare expiry timestamptz;
        consent timestamptz;
        initial_until timestamptz;
begin
  if new.operation='WITHDRAW' then return new; end if;
  select coalesce(p.wire_sequence,p.sequence)+case when d.absent_at is not null then 0 else 1 end
    into new.wire_sequence
    from ouf_onboarding.row_control_event p
    left join ouf_onboarding.row_control_delivery d on d.event_id=p.event_id and d.recipient='UDP'
    where (p.tenant_id,p.source_id,p.producer,p.stream,p.sequence)=
          (new.tenant_id,new.source_id,new.producer,new.stream,new.sequence-1);
  if new.wire_sequence=new.sequence then new.wire_sequence:=null; end if;
  if new.sequence>1 and (new.operation='PUBLISH' or new.stream=ouf_onboarding.row_read_stream(new.bundle_ref,'INGESTION_RUNTIME'))
      and exists(select from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.row_periodic_preflight f
        using(publication_id) where b.bundle_ref=new.bundle_ref) then
    select coalesce(p.ingestion_sequence,p.sequence)+case when d.absent_at is null then 1 else 0 end
      into new.ingestion_sequence
      from ouf_onboarding.row_control_event p
      join ouf_onboarding.row_control_delivery d on d.event_id=p.event_id and d.recipient='INGESTION_RUNTIME'
      where (p.tenant_id,p.source_id,p.producer,p.stream,p.sequence)=
            (new.tenant_id,new.source_id,new.producer,new.stream,new.sequence-1);
  end if;
  -- A V62 writer has no proof deadline. Preserve its write as unproven.
  if new.allowed and new.fresh_until is null then return new; end if;
  perform 1 from ouf_onboarding.source where source_id=new.source_id for update;
  select (b.artifact::jsonb->>'configRevision')::bigint into strict new.config_revision
    from ouf_onboarding.row_mapping_bundle b where b.bundle_ref=new.bundle_ref
      and b.source_id=new.source_id and b.tenant_id=new.tenant_id;
  new.withdrawal_head:=ouf_onboarding.row_withdrawal_head(new.tenant_id,new.source_id);
  if new.allowed then
    if new.renewal then
      select clock_timestamp()+interval '24 hours' into expiry
        from ouf_onboarding.row_mapping_bundle b
        join ouf_onboarding.row_lot_command j on j.bundle_ref=b.bundle_ref and j.operation='INSTALL'
        join ouf_onboarding.row_lot_delivery d on d.event_id=j.event_id
        where b.bundle_ref=new.bundle_ref and new.sequence>1
          and (d.state='ACK' and exists(select from ouf_onboarding.csv_execution x where x.publication_id=b.publication_id and x.phase='VISIBLE')
            or exists(select from ouf_onboarding.row_periodic_preflight f where f.publication_id=b.publication_id));
    else
      select min((proof->>'expiresAt')::timestamptz) into expiry
        from ouf_onboarding.row_mapping_bundle b
        join ouf_onboarding.row_mapping_check c using(publication_id)
        join ouf_onboarding.managed_onboarding_review r on r.challenge_id=c.challenge_id and r.readiness_generation=c.generation
        left join ouf_onboarding.csv_execution x on x.publication_id=b.publication_id and x.proof_generation>0
        cross join lateral jsonb_array_elements(case when x.practice_id is null then c.archive::jsonb->'attestations'
          when x.incident is null and x.candidate::jsonb->'mapping'=b.artifact::jsonb
            and x.facts::jsonb->>'candidateHash'=c.candidate_hash then x.proofs::jsonb->'items' end) proof
        where b.bundle_ref=new.bundle_ref having count(*)=2 and count(distinct proof->>'consumer')=2;
    end if;
    if exists(select from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.row_periodic_preflight f
        using(publication_id) where b.bundle_ref=new.bundle_ref) then
      select l.consent_until into strict consent from ouf_onboarding.row_periodic_lifecycle l
        where l.bundle_ref=new.bundle_ref and l.state in ('ACTIVE','WAITING')
          -- Activation writes PUBLISH just before APPROVED becomes ACTIVE in the same transaction.
          and (l.activated or new.operation='PUBLISH' and new.sequence=1 and not new.renewal);
      if new.operation='MAPPING_READ' and new.sequence=1 then
        select a.valid_until into initial_until from ouf_onboarding.row_periodic_lifecycle l
          join ouf_onboarding.row_periodic_preflight_issue i using(publication_id)
          left join ouf_onboarding.row_periodic_initial a using(preflight_hash)
          where l.bundle_ref=new.bundle_ref order by i.sequence_no desc limit 1;
        if initial_until is not null then expiry:=initial_until; end if;
      end if;
      new.fresh_until:=least(new.fresh_until,consent);
    end if;
    if new.fresh_until is null or expiry is null or new.withdrawal_head is null or new.config_revision is null
       or exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=new.bundle_ref)
    then raise exception 'ROW_PROOF_REQUIRED'; end if;
    new.fresh_until:=least(new.fresh_until,expiry,new.effective_at+interval '24 hours');
    if new.fresh_until<=clock_timestamp() then raise exception 'ROW_EXPIRED'; end if;
    -- At most one renewal per stream is on its way: an old backlog must not stop it.
    if not new.renewal then perform ouf_onboarding.row_admit(new.tenant_id,new.source_id,2); end if;
  else
    new.fresh_until:=new.effective_at;
  end if;
  return new;
end $$;
