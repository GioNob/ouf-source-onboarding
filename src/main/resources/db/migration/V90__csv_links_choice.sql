-- Absence preserves every previous decision. Only an explicit approval can opt in.
alter table ouf_onboarding.approval_decision
  add column csv_open_links_v1 boolean,
  add constraint csv_open_links_approval check
    (csv_open_links_v1 is null or (csv_open_links_v1 is true and decision='APPROVE'));
