-- Automatic reopening of an expired review: one durable attempt at a time, with a growing wait.
-- The row belongs to one challenge and disappears when the review reopens.
create table ouf_onboarding.csv_review_reopen (
  practice_id uuid primary key references ouf_onboarding.csv_practice,
  challenge_id uuid not null,
  attempts integer not null check(attempts between 1 and 5),
  retry_at timestamptz not null
);
create index csv_review_reopen_due on ouf_onboarding.csv_review_reopen(retry_at);
