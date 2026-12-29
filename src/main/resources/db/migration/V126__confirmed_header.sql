-- No backfill. Legacy row selection did not prove a THS header decision.
alter table ouf_onboarding.managed_file_asset add column confirmed_header_hash text
  check (confirmed_header_hash is null or (media_type='text/csv' and confirmed_header_hash ~ '^sha256:[a-f0-9]{64}$'));
