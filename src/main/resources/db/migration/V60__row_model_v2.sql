create table ouf_onboarding.row_csv_review (
  tenant_id text not null, practice_id uuid not null references ouf_onboarding.onboarding_version(onboarding_version_id),
  analysis_id uuid not null, source_id text not null, asset_id uuid not null,
  expected_version integer not null, material text not null, material_hash char(71) not null,
  evidence_hash char(71) not null,
  receipt_id uuid unique, callback_hash char(71), model text, manifest text,
  primary key (tenant_id,practice_id), unique(tenant_id,analysis_id)
);
create table ouf_onboarding.row_review_link (
  version_id uuid not null references ouf_onboarding.onboarding_version(onboarding_version_id),
  draft_version bigint not null, tenant_id text not null, subject_id text not null, material text not null,
  primary key(version_id,draft_version)
);
-- Additive. V59 reads and writes keep their original tables and constraints.
create table ouf_onboarding.row_model_intent (
  tenant_id text not null, issuer text not null, subject_id text not null,
  batch_id text not null, operation text not null check (operation in ('PROJECT','PROPOSE')),
  command_key uuid not null, analysis_id uuid not null, practice_id uuid not null,
  request_hash char(71) not null, event_id uuid references ouf_onboarding.row_model_history(event_id),
  rejection text, created_at timestamptz not null default clock_timestamp(),
  primary key (tenant_id,issuer,subject_id,batch_id,operation,command_key),
  check (event_id is null or rejection is null)
);

create table ouf_onboarding.row_mapping_bundle (
  bundle_ref text primary key, publication_id uuid not null unique references ouf_onboarding.published_configuration(publication_id),
  tenant_id text not null, source_id text not null, analysis_id uuid not null,
  bundle_hash char(71) not null unique, receipt_ref text not null, artifact text not null,
  approved_model text not null, manifest text not null, created_at timestamptz not null default clock_timestamp()
);
create trigger row_mapping_immutable before update or delete on ouf_onboarding.row_mapping_bundle
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- Local publication notice. The two artifacts are served through authenticated pull only.
create table ouf_onboarding.row_mapping_outbox (
  publication_id uuid primary key references ouf_onboarding.row_mapping_bundle(publication_id),
  bundle_ref text not null unique references ouf_onboarding.row_mapping_bundle(bundle_ref),
  bundle_hash char(71) not null, created_at timestamptz not null default clock_timestamp()
);

create table ouf_onboarding.row_lot_outcome (
  lot_key char(71) primary key, bundle_ref text not null references ouf_onboarding.row_mapping_bundle(bundle_ref),
  lot_id uuid not null, outcome_hash char(71) not null, receipt_id uuid not null unique, artifact text not null,
  created_at timestamptz not null default clock_timestamp()
);
create index row_lot_lookup on ouf_onboarding.row_lot_outcome(lot_id,bundle_ref);
create trigger row_lot_immutable before update or delete on ouf_onboarding.row_lot_outcome
  for each row execute function ouf_onboarding.reject_api_unit_mutation();
create table ouf_onboarding.row_lot_conflict (
  lot_key char(71) primary key references ouf_onboarding.row_lot_outcome(lot_key),
  conflicting_hash char(71) not null, detected_at timestamptz not null default clock_timestamp()
);
