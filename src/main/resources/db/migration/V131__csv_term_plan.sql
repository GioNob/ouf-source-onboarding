-- The document never contains HUMAN credentials, file samples or raw owner responses.
create table ouf_onboarding.csv_term_plan (
  practice_id uuid not null references ouf_onboarding.csv_practice,
  plan_id uuid primary key,
  challenge_id uuid not null references ouf_onboarding.approval_challenge,
  version bigint not null check (version>0),
  state text not null check (state in ('EDITING','PREPARING','READY','PUBLISHING','REFRESHING','DONE','CANCELLED')),
  reason text,
  retry_at timestamptz,
  document jsonb not null,
  unique (practice_id,version),
  check (document->>'state'=state and document->>'planId'=plan_id::text)
);
create unique index csv_term_plan_active on ouf_onboarding.csv_term_plan(practice_id)
  where state not in ('DONE','CANCELLED');
