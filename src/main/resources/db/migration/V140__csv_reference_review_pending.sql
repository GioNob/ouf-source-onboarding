-- One snapshot per DISCOVER lease. Existing work has no proven questions until the next complete discovery.
-- The work primary key (practice_id, operation) is also the MCP lookup index.
alter table ouf_onboarding.csv_reference_work
  add column review_version bigint,
  add column review_revision integer,
  add column review_until timestamptz,
  add column pending_rules uuid[] not null default '{}';
