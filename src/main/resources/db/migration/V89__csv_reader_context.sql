-- Immutable MCP snapshots for practices with reader proofs.
alter table ouf_onboarding.csv_reader_proofs add column initial_revision integer not null check (initial_revision >= 0);
alter table ouf_onboarding.csv_revision
  add column reader_revision integer check (reader_revision >= 0),
  add column reader_scope text unique check (reader_scope ~ '^sha256:[0-9a-f]{64}$'),
  add constraint csv_reader_context_pair check ((reader_revision is null) = (reader_scope is null));

-- One typed attempt spans two endpoints. Remember which one owns the pending
-- response, including a 429 or a crash before the result could be recorded.
alter table ouf_onboarding.api_fetch_recovery
  add column reader_catalog boolean not null default false;
