-- How large the loading of a checked table is. The measures belong to the receipt and never change:
-- the limits are those of the installation when the card is read. Counts only, never values.
create table ouf_onboarding.csv_lot_size (
  practice_id uuid, revision int,
  file_rows int not null check(file_rows>=0), included_rows int not null check(included_rows between 0 and file_rows),
  elements bigint not null check(elements>=0), state_bytes bigint not null check(state_bytes>0),
  delivery_bytes bigint not null check(delivery_bytes>=0),
  -- The same table without the columns that only describe linked objects.
  own_elements bigint not null check(own_elements between 0 and elements), own_state_bytes bigint not null check(own_state_bytes>0),
  own_delivery_bytes bigint not null check(own_delivery_bytes>=0),
  recorded_at timestamptz not null default clock_timestamp(),
  primary key(practice_id,revision),
  foreign key(practice_id,revision) references ouf_onboarding.csv_receipt
);
create trigger csv_lot_size_immutable before update or delete on ouf_onboarding.csv_lot_size
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
