-- A delivery is immutable. Its incident can still receive later observations.
create table ouf_onboarding.schema_delivery_receipt (
    delivery_hash text primary key,
    request_hash text not null,
    receipt text not null
);

-- A Semantic notification can resume its scan after the CSV barrier committed.
alter table ouf_onboarding.row_model_catalog_event add column csv_epoch bigint;
