-- One immutable projection per review. The receipt, model, access choices and
-- exact Semantic bindings already belong to csv_review and csv_receipt.
create table ouf_onboarding.csv_meaning_metadata (
  challenge_id uuid primary key references ouf_onboarding.csv_review(challenge_id),
  profile_hash char(71) not null check (profile_hash ~ '^sha256:[0-9a-f]{64}$'),
  labels jsonb not null check (jsonb_typeof(labels)='object')
);
create trigger csv_meaning_metadata_immutable before update or delete on ouf_onboarding.csv_meaning_metadata
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
