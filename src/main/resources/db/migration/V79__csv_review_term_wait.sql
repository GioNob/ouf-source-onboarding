-- A verification outage may end without replacing or extending the human challenge.
alter table ouf_onboarding.approval_challenge add column csv_term_wait jsonb;
