-- A revocation concerns the client it names. It also ends the source when that client was the reader in force at the
-- moment of the recording: the fact is written once, because a later change of reader must not open the source again.
-- Existing rows, and those of the previous version, keep the effect they had: they end the source.
alter table ouf_authorization.row_iam_revocation add column closes boolean not null default true;
