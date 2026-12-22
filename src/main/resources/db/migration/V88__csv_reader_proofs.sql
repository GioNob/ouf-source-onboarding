-- Absence means legacy. The policy digest also fences typed drafts from older owners.
create table ouf_onboarding.csv_reader_proofs (
  practice_id uuid primary key references ouf_onboarding.csv_practice,
  contract text not null check (contract='ouf.csv-reader-proofs.v1'),
  full_document text not null check (octet_length(full_document)<=524288),
  full_hash text not null check (full_hash ~ '^sha256:[0-9a-f]{64}$'),
  transport text not null check (octet_length(transport)<=262144),
  proof_hash text not null check (proof_hash ~ '^sha256:[0-9a-f]{64}$')
);
create trigger csv_reader_proofs_immutable before update or delete on ouf_onboarding.csv_reader_proofs
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

alter table ouf_onboarding.csv_pin add column reader_pin_hash text
  check (reader_pin_hash is null or reader_pin_hash ~ '^sha256:[0-9a-f]{64}$');

-- The predecessor backfills missing assessments, even after a concurrent receipt
-- retires the reader budget. The immutable proof owns all revisions of the practice.
create function ouf_onboarding.csv_legacy_assessment() returns trigger language plpgsql as $$
begin
  if exists (select from ouf_onboarding.csv_reader_proofs
             where practice_id=split_part(new.resource_key,':',1)::uuid)
  then return null; end if;
  return new;
end $$;
create trigger csv_legacy_assessment before insert on ouf_onboarding.api_fetch_recovery
  for each row when (new.binding_ref='csv-assessment-v1')
  execute function ouf_onboarding.csv_legacy_assessment();

-- A predecessor does not know how to claim a typed execution. A fresh nonce
-- must accompany each lease, including one reclaimed after a crash.
alter table ouf_onboarding.csv_execution add column reader_claim uuid;
create function ouf_onboarding.csv_reader_lease() returns trigger language plpgsql as $$
begin
  if new.reader_claim is not distinct from old.reader_claim and exists (
      select from ouf_onboarding.csv_reader_proofs where practice_id=new.practice_id)
  then
    -- Move only the due time. Suppress RETURNING so the predecessor gets no work.
    update ouf_onboarding.csv_execution
       set next_at=greatest(next_at,clock_timestamp()+interval '1 minute')
     where practice_id=old.practice_id;
    return null;
  end if;
  return new;
end $$;
create trigger csv_reader_lease before update of fence on ouf_onboarding.csv_execution
  for each row when (new.fence is not null and new.fence is distinct from old.fence)
  execute function ouf_onboarding.csv_reader_lease();
