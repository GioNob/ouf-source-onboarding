-- A row that cannot be an object waits outside, and the others enter. What a person says about the rows of a file:
-- which ones are not data, and which keys the source guarantees. Positions and column names, never values.
create table ouf_onboarding.csv_row_choice (
  practice_id uuid not null, revision int not null check(revision>1),
  -- The card of the choice. Null when a new plan has another key: its answer is forgotten, nobody has chosen.
  challenge_id uuid references ouf_onboarding.approval_challenge,
  tenant_id text not null, issuer text not null, subject_id text not null, command_key uuid not null,
  request_hash char(71) not null,
  choices text not null,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  unique(tenant_id,issuer,subject_id,command_key),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create trigger csv_row_choice_immutable before update or delete on ouf_onboarding.csv_row_choice
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Which rows of the verified revision enter: the digest is part of the approved configuration.
create table ouf_onboarding.csv_row_outcome (
  practice_id uuid not null, revision int not null,
  outcome_hash char(71) not null,
  row_count int not null check(row_count>0), entered_rows int not null check(entered_rows>0),
  held_rows int not null check(held_rows between 0 and row_count-entered_rows),
  counts text not null,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  foreign key(practice_id,revision) references ouf_onboarding.csv_receipt
);
create trigger csv_row_outcome_immutable before update or delete on ouf_onboarding.csv_row_outcome
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- A better key, or a link that may be missing, is suggested to the agent once. The first command keeps its answer.
create table ouf_onboarding.csv_row_return (
  practice_id uuid not null references ouf_onboarding.csv_practice, code text not null,
  request_hash char(71) not null, recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,code)
);

-- The last proposal without any row that can enter: its page shows the rows and the reasons.
create table ouf_onboarding.csv_row_refusal (
  practice_id uuid primary key references ouf_onboarding.csv_practice,
  -- The draft the proposal was made on: the row says nothing once the practice advances.
  draft_version int not null check(draft_version>0),
  request_hash char(71) not null, basis text not null,
  recorded_at timestamptz not null default clock_timestamp()
);
