-- The highest size that ouf.onboarding.files.csv.max-bytes can have (CsvLimits.BYTES). Other formats keep theirs.
alter table ouf_onboarding.managed_file_asset
  drop constraint managed_file_asset_size_bytes_check,
  add constraint managed_file_asset_size_bytes_check
    check (size_bytes between 1 and case when media_type='text/csv' then 104857600 else 10485760 end);
-- These two only repeat the size of an asset.
alter table ouf_onboarding.managed_file_upload_attempt
  drop constraint managed_file_upload_attempt_size_bytes_check,
  add constraint managed_file_upload_attempt_size_bytes_check check (size_bytes between 1 and 104857600);
alter table ouf_onboarding.managed_file_owner_reconciliation
  drop constraint managed_file_owner_reconciliation_size_bytes_check,
  add constraint managed_file_owner_reconciliation_size_bytes_check check (size_bytes between 1 and 104857600);
