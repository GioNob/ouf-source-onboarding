-- THS binds the exact choice before forwarding. Registration commits the asset and receipt together.
alter table ouf_onboarding.managed_file_handoff
  add column upload_intent text check (upload_intent ~ '^sha256:[0-9a-f]{64}$');
