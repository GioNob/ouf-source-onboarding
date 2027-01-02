-- A wait keeps its cause: a new credential of the source ends only the waits that the previous one had caused.
alter table ouf_onboarding.api_fetch_recovery add column credential_rejected boolean not null default false;
