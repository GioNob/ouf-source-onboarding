-- Serialized by the existing practice lock. The position is local to one review.
create table ouf_onboarding.csv_discovery_offer (
  practice_id uuid not null,
  challenge_id uuid not null references ouf_onboarding.csv_review(challenge_id),
  discovery_version bigint not null check (discovery_version > 0),
  practice_version integer not null check (practice_version > 0),
  ordinal integer not null,
  generation integer not null,
  operation_id uuid not null references ouf_onboarding.csv_discovery_eligibility(operation_id),
  sequence bigint not null check (sequence > 0),
  offer_id uuid,
  state text not null check (state in ('QUEUED','SEARCHING','RETRY_WAIT','PARTIAL','CANDIDATE_AVAILABLE',
      'NO_MATCH','BLOCKED','CANCELLED','DISMISSED','TERM_REVIEW_REQUIRED','READY_FOR_REVISION')),
  tenant_id text not null, issuer text not null, subject_id text not null,
  command_key uuid not null,
  request_hash text not null check (request_hash ~ '^sha256:[0-9a-f]{64}$'),
  request jsonb not null,
  receipt jsonb not null,
  verified jsonb,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key (challenge_id,discovery_version),
  unique (tenant_id,issuer,subject_id,command_key),
  foreign key (practice_id,ordinal,generation)
    references ouf_onboarding.csv_discovery_eligibility(practice_id,ordinal,generation),
  check (jsonb_typeof(request)='object' and jsonb_typeof(receipt)='object'),
  check ((state='CANDIDATE_AVAILABLE')=(verified is not null))
);
create unique index csv_discovery_delivery_sequence on ouf_onboarding.csv_discovery_offer(operation_id,sequence)
  where request ? 'discoveryUpdate';
create index csv_discovery_latest on ouf_onboarding.csv_discovery_offer(challenge_id,ordinal,discovery_version desc);
create unique index csv_discovery_one_decision on ouf_onboarding.csv_discovery_offer(offer_id)
  where request ? 'action';
create trigger csv_discovery_offer_history before update or delete on ouf_onboarding.csv_discovery_offer
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
