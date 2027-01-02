-- Additive, no conversion of historical approvals and no raw observations.
create table ouf_onboarding.codelist_preliminary (
  tenant_id text not null, operation_hash char(71) not null,
  practice_id uuid not null, analysis_id uuid not null, revision integer not null check(revision>0),
  field_name text not null, basis text not null check(basis in ('CSV_FILE','FIRST_API_LOT')),
  checkpoint text not null check(checkpoint in ('EVIDENCE_PENDING','VERIFYING','VERIFIED','ABSTAINED')),
  evidence_hash char(71), evidence_ref text, lot_ref text, epoch text,
  next_offset integer not null default 0 check(next_offset>=0),
  fence bigint not null default 1, updated_at timestamptz not null default clock_timestamp(),
  primary key (tenant_id,operation_hash)
);

create table ouf_onboarding.codelist_practice (
  tenant_id text not null, practice_id uuid not null, analysis_id uuid not null,
  revision integer not null check (revision>0), field_name text not null,
  expected_version integer not null, profile text not null check(profile='ouf.codelist.v1'),
  checkpoint text not null check(checkpoint in ('VERIFIED','VERIFIED_PARTIAL','APPROVED')),
  evidence_ref text not null, evidence_hash char(71) not null,
  receipt_hash char(71) not null, receipt text not null, candidate text not null,
  decision_id uuid, approved_rule text,
  primary key (tenant_id,practice_id,analysis_id,revision,field_name),
  unique (tenant_id,receipt_hash),
  check ((checkpoint='APPROVED')=(decision_id is not null)),
  check ((decision_id is null)=(approved_rule is null))
);
