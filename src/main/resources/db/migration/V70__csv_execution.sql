-- Freeze the parser choice when the profiling job is admitted, including across restart.
alter table ouf_onboarding.file_profile_job add column csv_v2 boolean not null default false;
alter table ouf_onboarding.csv_transition add column correction text;

-- V68 owns the selection and THS history. One continuation per confirmed selection.
create table ouf_onboarding.csv_execution (
  practice_id uuid primary key references ouf_onboarding.csv_practice,
  challenge_id uuid not null unique references ouf_onboarding.csv_review(challenge_id),
  publication_id uuid not null unique default gen_random_uuid(),
  phase text not null default 'APPROVED' check (phase in
    ('APPROVED','PREFLIGHT','CHECKING','PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING','VISIBLE','BLOCKED')),
  started_at timestamptz not null default clock_timestamp(),
  next_at timestamptz not null default clock_timestamp(),
  attempts int not null default 0 check(attempts between 0 and 128),
  fence uuid, lease_until timestamptz, incident text,
  candidate text, facts text, binding char(71) not null, proofs text,
  scope_hash char(64) unique, request_body text, pair text, receipt_id uuid references ouf_onboarding.row_lot_outcome(receipt_id),
  observed_head text, visible_head text, check ((pair is null)=(request_body is null)),
  check ((fence is null)=(lease_until is null)),
  check (phase<>'VISIBLE' or (visible_head is not null and receipt_id is not null))
);
create index csv_execution_pending on ouf_onboarding.csv_execution(next_at,practice_id)
  where phase not in ('VISIBLE','BLOCKED','EXECUTING','INSTALLED') and incident is null;

-- Only the Ingestion PUBLISH waits. The two streams consumed by UDP to
-- authorize INSTALL are never gated by this view.
create view ouf_onboarding.csv_publish_wait as
  select x.publication_id from ouf_onboarding.csv_execution x
  where not exists (
    select from ouf_onboarding.row_mapping_bundle b
    join ouf_onboarding.row_lot_command j on j.bundle_ref=b.bundle_ref and j.operation='INSTALL'
      and j.scope_hash=x.scope_hash and j.tenant_id=b.tenant_id and j.source_id=b.source_id
    join ouf_onboarding.row_lot_delivery d on d.event_id=j.event_id and d.recipient='UDP'
    where b.publication_id=x.publication_id and d.state='ACK' and d.ack_at is not null
      and d.receipt_ref is not null and d.body_hash is not null);

create table ouf_onboarding.csv_assent (
  practice_id uuid references ouf_onboarding.csv_execution,
  producer text check(producer in ('ONBOARDING','AUTHORIZATION')),
  installed text not null, partition_head text not null, decision text not null,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,producer)
);
create trigger csv_assent_immutable before update or delete on ouf_onboarding.csv_assent
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Extend the V68 guard only for this attested transition. No editable source or configuration.
create or replace function ouf_onboarding.guard_csv_draft() returns trigger language plpgsql as $$
begin
  if exists(select from ouf_onboarding.csv_practice where practice_id=old.onboarding_version_id)
      and (new.configuration is distinct from old.configuration or new.source_id<>old.source_id
        or not (new.state='REVOKED' or (old.state='DRAFT' and new.state='DRAFT')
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
