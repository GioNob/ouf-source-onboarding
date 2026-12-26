-- A lot of a periodic source that is still waiting when its attestation expires can go on. Additive: the previous
-- version keeps working with its own columns, and without this table the lot waits as before.
create table ouf_onboarding.row_periodic_renewal (
  publication_id uuid primary key references ouf_onboarding.row_periodic_preflight(publication_id),
  renew_at timestamptz, -- next examination of the decisions held by UDP. NULL: never examined
  renew_failures integer not null default 0,
  renew_bundle text, renew_version bigint, -- active policy of the last examination
  preflight_at timestamptz, -- next delivery of a new reservation to Ingestion. NULL: nobody is waiting for it
  preflight_failures integer not null default 0,
  check_at timestamptz, -- next check by Ingestion of the mapping under its new reservation. NULL: none is missing
  check_failures integer not null default 0,
  vetoed_at timestamptz -- Ingestion has answered that it can no longer read this mapping. Definitive
);
create index row_periodic_renewal_wanted on ouf_onboarding.row_periodic_renewal(preflight_at) where preflight_at is not null;
create index row_periodic_renewal_unchecked on ouf_onboarding.row_periodic_renewal(check_at) where check_at is not null;

-- As V83. A decision can also be renewed for the installed mapping of a periodic source.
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
        join ouf_onboarding.row_lot_command j on j.bundle_ref=b.bundle_ref and j.operation='INSTALL'
        join ouf_onboarding.row_lot_delivery d on d.event_id=j.event_id and d.state='ACK'
        where b.bundle_ref=new.bundle_ref and new.sequence>1
          and (exists(select from ouf_onboarding.csv_execution x where x.publication_id=b.publication_id and x.phase='VISIBLE')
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
