alter table ouf_onboarding.csv_transition
  drop constraint csv_transition_phase_check,
  add constraint csv_transition_phase_check check (phase in
    ('DRAFT','VERIFYING','PASS','BLOCKED','IN_REVIEW','CHANGES_REQUESTED','REJECTED','APPROVED','STALE','CURRENT'));
