-- A source is the list. Each version of it has its own practice, file, approval and package.
alter table ouf_onboarding.csv_practice drop constraint csv_practice_source_id_key;
-- The request that opened the practice, with the choice of the person: a new list, or the published version to replace.
alter table ouf_onboarding.csv_practice
  add column opening text,
  add column base_practice uuid references ouf_onboarding.csv_practice,
  add column list_version int not null default 1 check (list_version>0),
  add unique (source_id,list_version),
  add check ((base_practice is not null)=coalesce(opening::jsonb#>>'{destination,mode}'='REPLACE',false));

-- Since when everybody reads this version.
alter table ouf_onboarding.csv_execution add column visible_at timestamptz;

-- The metadata of a source describe the file of its first version. The file of a later one is proved by its own practice.
create function ouf_onboarding.csv_source_file(practice uuid,metadata jsonb) returns boolean language sql stable as $$
  select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_practice o
      on o.source_id=p.source_id and (o.tenant_id,o.issuer,o.subject_id)=(p.tenant_id,p.issuer,p.subject_id)
        and (o.practice_id=p.practice_id or p.base_practice is not null and o.base_practice is null)
    where p.practice_id=practice and metadata->>'managedTenantId'=o.tenant_id
      and metadata->>'managedFileAssetId'=o.asset_id::text and metadata->>'fileProfileId'=o.profile_id::text
      and metadata->>'contentHash'=o.source_document::jsonb#>>'{observed,fileHash}')
$$;

-- An approved version on its way to replace the published one. Only its own steps may use it: nobody reads it yet.
create function ouf_onboarding.csv_preparing(publication uuid) returns boolean language sql stable as $$
  select exists(select from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
    where x.publication_id=publication and p.base_practice is not null and x.incident is null
      and x.phase in ('CHECKING','PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING'))
$$;

create or replace view ouf_onboarding.row_live_decision as
select e.* from ouf_onboarding.row_control_event e
join ouf_onboarding.row_mapping_bundle b on b.bundle_ref=e.bundle_ref
  and b.tenant_id=e.tenant_id and b.source_id=e.source_id
join ouf_onboarding.published_configuration p using(publication_id)
join ouf_onboarding.source s on s.source_id=e.source_id
join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
where e.allowed and (p.active or ouf_onboarding.csv_preparing(p.publication_id)) and p.source_id=e.source_id and s.status<>'DISABLED'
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

-- V70, with one more transition: the version that has just been promoted takes the place of its base.
create or replace function ouf_onboarding.guard_csv_draft() returns trigger language plpgsql as $$
begin
  if exists(select from ouf_onboarding.csv_practice where practice_id=old.onboarding_version_id)
      and (new.configuration is distinct from old.configuration or new.source_id<>old.source_id
        or not (new.state='REVOKED' or (old.state='DRAFT' and new.state='DRAFT')
          or (old.state='ACTIVE' and new.state='SUPERSEDED' and old.lock_version=new.lock_version
            and new.configuration_hash=old.configuration_hash and exists(
              select from ouf_onboarding.csv_practice n join ouf_onboarding.csv_execution y using(practice_id)
              join ouf_onboarding.onboarding_version w on w.onboarding_version_id=n.practice_id and w.state='ACTIVE'
              where n.base_practice=old.onboarding_version_id and n.source_id=old.source_id
                and y.phase='PROMOTING' and y.receipt_id is not null and y.incident is null))
          or (old.state='DRAFT' and new.state='ACTIVE' and old.lock_version=new.lock_version and exists(
            select from ouf_onboarding.csv_execution x
            join ouf_onboarding.csv_transition t on t.practice_id=x.practice_id and t.version=old.lock_version
            join ouf_onboarding.csv_review r on r.challenge_id=x.challenge_id and r.practice_id=t.practice_id and r.revision=t.revision
            join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
            join ouf_onboarding.row_mapping_check c on c.challenge_id=x.challenge_id and c.publication_id=x.publication_id
            where t.phase='APPROVED' and x.phase='CHECKING' and x.practice_id=old.onboarding_version_id
              and x.lease_until>clock_timestamp() and new.configuration_hash=d.target_hash
              and c.candidate_hash=x.facts::jsonb->>'candidateHash'
              and c.archive::jsonb->'attestations'=(x.proofs::jsonb->'items') and jsonb_array_length((x.proofs::jsonb->'items'))=2)))) then
    raise check_violation using message='CSV practice requires a verified executable revision';
  end if;
  return new;
end $$;
