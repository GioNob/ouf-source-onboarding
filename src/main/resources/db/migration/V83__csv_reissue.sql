-- The confirmation deadline of a challenge concerns its signature only.
-- A separate THS consent deadline, when supplied, survives every technical generation.
alter table ouf_onboarding.approval_decision add column consent_until timestamptz;
alter table ouf_onboarding.csv_execution
  add column proof_generation bigint not null default 0,
  add column reissue text check (reissue in ('PREFLIGHT','CHECKING','READERS','GRANT'));

alter table ouf_onboarding.csv_assent drop constraint csv_assent_pkey,
  add column proof_generation bigint not null default 0,
  add primary key(practice_id,producer,proof_generation);

create table ouf_onboarding.csv_proof_history (
  practice_id uuid references ouf_onboarding.csv_execution,
  proof_generation bigint not null, facts text not null, proofs text not null, pair text,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,proof_generation)
);
create trigger csv_proof_history_immutable before update or delete on ouf_onboarding.csv_proof_history
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- A successor needs a durable negative lookup for the exact previous command.
alter table ouf_onboarding.row_lot_command add column replaces uuid unique references ouf_onboarding.row_lot_command;
drop index ouf_onboarding.row_install_scope;
create unique index row_install_scope on ouf_onboarding.row_lot_command(scope_hash)
  where operation='INSTALL' and replaces is null;
create function ouf_onboarding.csv_install_successor() returns trigger language plpgsql as $$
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
  ) then raise exception 'CSV_INSTALL_NOT_RECONCILED'; end if;
  return new;
end $$;
create trigger csv_install_successor before insert on ouf_onboarding.row_lot_command
  for each row execute function ouf_onboarding.csv_install_successor();


create or replace function ouf_onboarding.row_freeze_control() returns trigger language plpgsql as $$
declare expiry timestamptz;
begin
  if new.operation='WITHDRAW' then return new; end if;
  select coalesce(p.wire_sequence,p.sequence)+case when p.renewal and d.absent_at is not null then 0 else 1 end
    into new.wire_sequence
    from ouf_onboarding.row_control_event p
    left join ouf_onboarding.row_control_delivery d on d.event_id=p.event_id and d.recipient='UDP'
    where (p.tenant_id,p.source_id,p.producer,p.stream,p.sequence)=
          (new.tenant_id,new.source_id,new.producer,new.stream,new.sequence-1);
  if new.wire_sequence=new.sequence then new.wire_sequence:=null; end if;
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
        join ouf_onboarding.csv_execution x on x.publication_id=b.publication_id and x.phase='VISIBLE'
        join ouf_onboarding.row_lot_command j on j.bundle_ref=b.bundle_ref and j.operation='INSTALL'
        join ouf_onboarding.row_lot_delivery d on d.event_id=j.event_id and d.state='ACK'
        where b.bundle_ref=new.bundle_ref and new.sequence>1;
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
