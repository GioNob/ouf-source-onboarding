alter table ouf_onboarding.api_fetch_recovery
  add column ready_epoch bigint not null default 0 check (ready_epoch >= 0);
