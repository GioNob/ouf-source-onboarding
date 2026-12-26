-- Each issue keeps the installed route that authorized it. The original candidate never changes.
alter table ouf_onboarding.row_periodic_preflight_issue add column binding_hash text, add column fetch_scope text;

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

-- The first published slot fixes the partition for all successors (RowPeriodicSlot.advance).
-- Until then a refused HEAD blocks only that exact query. INSTALLED identifies the immutable candidate.
alter table ouf_onboarding.row_periodic_slot add column head_query_hash text not null
  check (head_query_hash ~ '^sha256:[0-9a-f]{64}$');

-- Unlike freshness, a recorded refusal survives the end of the day.
create function ouf_onboarding.row_periodic_refusal(t text,s text,ref text,h text)
returns text language sql stable as $$
  select case
    when exists(select from ouf_authorization.row_iam_revocation where tenant_id=t and source_id=s and closes)
      or exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=ref)
      or exists(select from ouf_onboarding.row_control_event
          where tenant_id=t and source_id=s and bundle_ref=ref and not allowed) then 'REVOKED'
    when exists(select from ouf_onboarding.row_periodic_veto v
          where v.tenant_id=t and v.source_id=s and v.scope_hash=h
            and (v.operation='INSTALLED' or exists(select from ouf_onboarding.row_periodic_slot k
              where k.scope_hash=h and k.generation=1 and k.head_query_hash=v.query_hash)))
      or exists(select from ouf_onboarding.row_periodic_renewal r
          join ouf_onboarding.row_mapping_bundle b using(publication_id)
          where b.bundle_ref=ref and r.vetoed_at is not null) then 'VETO'
  end
$$;

create view ouf_onboarding.row_periodic_stopped as
select b.bundle_ref,f.publication_id
from ouf_onboarding.row_periodic_preflight f
join ouf_onboarding.row_mapping_bundle b using(publication_id,tenant_id,source_id)
join ouf_onboarding.published_configuration p using(publication_id,source_id)
join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
join ouf_onboarding.source s on s.source_id=f.source_id
where not p.active or s.status='DISABLED' or v.state<>'ACTIVE'
  or ouf_onboarding.row_periodic_refusal(f.tenant_id,f.source_id,b.bundle_ref,f.scope_hash) is not null;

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

-- V103: only periodic publications may renew before the INSTALL receipt.
create or replace function ouf_onboarding.row_freeze_control() returns trigger language plpgsql as $$
declare expiry timestamptz;
begin
  if new.operation='WITHDRAW' then return new; end if;
  select coalesce(p.wire_sequence,p.sequence)+case when (p.renewal or exists(select from ouf_onboarding.row_periodic_preflight f
      join ouf_onboarding.row_mapping_bundle b using(publication_id) where b.bundle_ref=p.bundle_ref)) and d.absent_at is not null then 0 else 1 end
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
