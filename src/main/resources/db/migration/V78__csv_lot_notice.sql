-- The state of the lot as told by Ingestion with its last request. Only shown to the person: it authorizes and
-- closes nothing. Additive: the previous version ignores it.
alter table ouf_onboarding.csv_execution add column lot_notice text;
