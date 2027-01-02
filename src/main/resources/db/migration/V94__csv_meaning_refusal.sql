-- A verification that refused a person's selection. The practice returns by itself to the last verified
-- card, and the columns that did not succeed stay marked until another complete selection.
create table ouf_onboarding.csv_meaning_refusal (
  practice_id uuid not null, revision integer not null,
  reason text not null check(reason in ('ABSTAINED','REFUSED','BLOCKED')),
  columns text not null check(octet_length(columns)<=262144),
  -- Versions of the complete selections with this same content: none of them is proposed again automatically.
  commands integer[] not null check(cardinality(commands)>0),
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  foreign key(practice_id,revision) references ouf_onboarding.csv_revision
);
create trigger csv_meaning_refusal_immutable before update or delete on ouf_onboarding.csv_meaning_refusal
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
