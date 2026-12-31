-- A new batch may reuse the same opaque option. Keep the old command receipts
-- and the tenant-wide single open proposal index from V139.
alter table ouf_onboarding.csv_reference_preparation
  drop constraint csv_reference_preparation_pkey,
  add column preparation_no bigint generated always as identity primary key;
create unique index csv_reference_open_option on ouf_onboarding.csv_reference_preparation(option_id)
  where not completed;
create index csv_reference_previous_batch on ouf_onboarding.csv_reference_preparation(tenant_id,semantic_id,preparation_no desc);

-- A page expiry forbids a new command. Only the exact command admitted while
-- fresh can still ask UDP for a receipt, with fresh HUMAN credentials.
alter table ouf_onboarding.csv_reference_seen
  add column command_key uuid,
  add column command_hash text,
  add constraint csv_reference_seen_command check ((command_key is null)=(command_hash is null));
create unique index csv_reference_doubt_key on ouf_onboarding.csv_reference_seen(command_key)
  where command_key is not null;

-- Waiting for promotion does not consume the transport retry budget.
alter table ouf_onboarding.csv_reference_delivery add column started_at timestamptz;
update ouf_onboarding.csv_reference_delivery set started_at=created_at where attempts>0;
