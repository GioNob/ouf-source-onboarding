-- Consecutive failures of the current phase drive the retry delay; attempts stays the overall budget.
alter table ouf_onboarding.csv_execution
  add column failures int not null default 0 check (failures >= 0);
