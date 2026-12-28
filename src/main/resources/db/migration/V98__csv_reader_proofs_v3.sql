-- The third contract tolerates a few unreadable cells. Saved proofs keep their contract, their bytes and their limit.
alter table ouf_onboarding.csv_reader_proofs
  drop constraint csv_reader_proofs_contract_check,
  add constraint csv_reader_proofs_contract_check
    check (contract in ('ouf.csv-reader-proofs.v1','ouf.csv-reader-proofs.v2','ouf.csv-reader-proofs.v3'));
