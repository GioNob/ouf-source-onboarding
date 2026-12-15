-- One namespace for both V63 queues. Evidence is not a lease or an authorization.
create table ouf_onboarding.csv_delivery_receipt (
  event_id uuid references ouf_onboarding.row_delivery_identity(event_id),
  recipient text check (recipient in ('UDP','INGESTION_RUNTIME')),
  body_hash text check (body_hash ~ '^sha256:[0-9a-f]{64}$'),
  receipt_ref text not null check (char_length(receipt_ref) between 1 and 256 and receipt_ref ~ '^[A-Za-z0-9:._/-]+$'),
  duplicate boolean not null,
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(event_id,recipient,body_hash)
);
create trigger csv_delivery_receipt_immutable before update or delete on ouf_onboarding.csv_delivery_receipt
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
