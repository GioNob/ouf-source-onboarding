-- One decision to continue with the already published lot. It never grants publication or changes the outcome.
create table ouf_onboarding.csv_anomaly_review (
  practice_id uuid primary key references ouf_onboarding.csv_execution,
  revision integer not null check (revision>0),
  challenge_id uuid not null references ouf_onboarding.csv_review(challenge_id),
  receipt_id uuid not null references ouf_onboarding.row_lot_outcome(receipt_id),
  actor_subject text not null,
  decided_at timestamptz not null default clock_timestamp()
);
