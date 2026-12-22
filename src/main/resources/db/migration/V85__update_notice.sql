-- One head per finding. Immutable proposal snapshots survive replacement.
create table ouf_onboarding.update_notice (
  tenant text not null, installation text not null, notice_id text not null,
  dedup_key text not null, revision integer not null check (revision > 0),
  proposal jsonb not null, state text not null, is_head boolean not null default true,
  last_seen timestamptz not null, due_at timestamptz,
  challenge uuid unique, expires_at timestamptz, decision_ref uuid unique,
  primary key (tenant, installation, notice_id, revision)
);
create unique index update_one_finding on ouf_onboarding.update_notice(tenant,installation,dedup_key) where is_head;
create unique index update_one_head on ouf_onboarding.update_notice(tenant,installation,notice_id) where is_head;
create table ouf_onboarding.update_history (
  seq bigint generated always as identity primary key,
  tenant text not null, installation text not null, notice_id text not null, revision integer not null,
  state text not null, actor text not null, detail jsonb not null,
  recorded_at timestamptz not null default clock_timestamp(),
  foreign key (tenant,installation,notice_id,revision)
    references ouf_onboarding.update_notice(tenant,installation,notice_id,revision)
);
create index update_history_lookup on ouf_onboarding.update_history(tenant,installation,notice_id,revision,seq);
create trigger update_history_append_only before update or delete on ouf_onboarding.update_history
  for each row execute function ouf_onboarding.reject_audit_change();

create table ouf_onboarding.update_command (
  tenant text not null, installation text not null, actor text not null, command_key text not null,
  request_hash text not null, response jsonb not null,
  primary key (tenant,installation,actor,command_key)
);
create table ouf_onboarding.update_release_outbox (
  decision_ref uuid primary key,
  tenant_id text not null, installation_id text not null, finding_id text not null, finding_revision integer not null,
  foreign key (tenant_id,installation_id,finding_id,finding_revision)
    references ouf_onboarding.update_notice(tenant,installation,notice_id,revision),
  delivery_key text not null unique, approver jsonb not null, grant_ref text not null,
  created_at timestamptz not null default clock_timestamp(),
  -- Delivery profile v1 permits one re-reservation after a complete negative lookup.
  attempts integer not null default 0 check (attempts between 0 and 2),
  first_reserved timestamptz, reconcile_after timestamptz,
  last_polled timestamptz, reserved_at timestamptz, consumed_at timestamptz,
  run_ref text unique, plan_hash text, receipt jsonb,
  check (run_ref is null or reserved_at is not null),
  check (consumed_at is null or (run_ref is not null and plan_hash is not null))
);
