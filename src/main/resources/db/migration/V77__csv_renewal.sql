-- Promoted CSV data stay readable while the permission is valid. Additive: the previous version keeps
-- working with its own columns, and without renewals the data are hidden again within 24 hours.

alter table ouf_onboarding.row_control_event
  -- A decision that extends an installed mapping. Only UDP receives it: Ingestion has finished with the lot.
  add column renewal boolean not null default false,
  -- The permission is missing now: a very short validity hides the data. A later renewal shows them again.
  add column closing boolean not null default false,
  -- Set only after a decision that UDP never received: its number is used again, because UDP requires no gap.
  add column wire_sequence bigint,
  add constraint row_renewal_kind check (not renewal or allowed and operation<>'WITHDRAW'),
  add constraint row_closing_kind check (not closing or renewal and operation='MAPPING_READ');

alter table ouf_onboarding.csv_execution
  add column renew_at timestamptz, -- NULL: never examined
  add column renew_failures integer not null default 0,
  add column renew_bundle text, -- active policy of the last examination
  add column renew_version bigint;
create index csv_execution_renewal on ouf_onboarding.csv_execution(renew_at) where phase='VISIBLE';

create or replace function ouf_onboarding.row_control_fanout() returns trigger language plpgsql as $$
begin
  if new.renewal then
    insert into ouf_onboarding.row_control_delivery(event_id,recipient) values (new.event_id,'UDP');
    return new;
  end if;
  insert into ouf_onboarding.row_control_delivery(event_id,recipient)
    values (new.event_id,'INGESTION_RUNTIME'),(new.event_id,'UDP');
  return new;
end $$;

-- As V63. Attestations prove that the consumers can read the mapping before it is installed: their expiry
-- limits the first decision and the installation, not the renewal of what is installed and unchanged.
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
        cross join lateral jsonb_array_elements(c.archive::jsonb->'attestations') proof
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

-- As V76, but a renewal does not end the decision bound to the receipts of the lot: that one lasts until its own expiry.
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
      and e.stream=jsonb_build_array('MAPPING_READ',e.bundle_ref,a.service_principal_id)::text
      and not exists(select from ouf_authorization.row_iam_revocation r where
        (r.tenant_id,r.source_id,r.principal)=(e.tenant_id,e.source_id,a.service_principal_id))));
