-- Immutable MCP snapshots. NULL identifies a predecessor, never a default revision.
alter table ouf_onboarding.csv_reader_proofs add column initial_revision integer check (initial_revision >= 0);
alter table ouf_onboarding.csv_revision
  add column reader_revision integer check (reader_revision >= 0),
  add column reader_scope text unique check (reader_scope ~ '^sha256:[0-9a-f]{64}$'),
  add constraint csv_reader_context_pair check ((reader_revision is null) = (reader_scope is null));
