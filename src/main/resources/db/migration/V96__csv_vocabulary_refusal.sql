-- The columns of the last refused proposal whose values were not recognized by their vocabulary.
-- The exchange answers with one column only: the others are read from the practice. Ordinals and counts, never values.
create table ouf_onboarding.csv_vocabulary_refusal (
  practice_id uuid primary key references ouf_onboarding.csv_practice,
  -- The draft the proposal was made on: the row says nothing once the practice advances.
  draft_version integer not null check(draft_version>0),
  pin_version integer not null check(pin_version>0),
  revision integer not null check(revision>0),
  request_hash char(71) not null, basis_hash char(71) not null,
  columns integer[] not null check(cardinality(columns)>0),
  -- The answer already given to that same command.
  summary text not null check(octet_length(summary)<=16384),
  recorded_at timestamptz not null default clock_timestamp()
);
