-- The second contract also counts Italian dates. Saved proofs keep their contract, their bytes and their limit.
alter table ouf_onboarding.csv_reader_proofs
  drop constraint csv_reader_proofs_contract_check,
  drop constraint csv_reader_proofs_full_document_check,
  add constraint csv_reader_proofs_contract_check
    check (contract in ('ouf.csv-reader-proofs.v1','ouf.csv-reader-proofs.v2')),
  add constraint csv_reader_proofs_full_document_check
    check (octet_length(full_document)<=case contract when 'ouf.csv-reader-proofs.v1' then 524288 else 1048576 end);
