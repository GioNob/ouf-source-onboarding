-- A grant limits the start time. Once activated, transient failures follow continuous recovery.
alter table ouf_onboarding.managed_profile_budget_session
  drop constraint managed_profile_budget_session_profile_check,
  add constraint managed_profile_budget_session_profile_check check (profile='managed-profile-continuous.v2'),
  drop column maximum_attempts;
alter table ouf_onboarding.managed_profile_budget_session
  rename column maximum_elapsed_seconds to start_within_seconds;
alter table ouf_onboarding.managed_profile_budget_session
  add constraint managed_profile_activation_window check
    (activated_at is null or activated_at >= issued_at and activated_at < expires_at);
