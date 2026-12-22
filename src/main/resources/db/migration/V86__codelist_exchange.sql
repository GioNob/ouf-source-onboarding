-- Only selectors, attestations and hashes. No cells, observations or credentials.
alter table ouf_onboarding.codelist_preliminary
    add column verification_pin integer check (verification_pin > 0),
    add column attestation char(71),
    add column mandate_hash char(71),
    add column api_pin text,
    add column api_profile_hash char(71),
    add column api_batch char(64),
    add column profile_id uuid,
    add column expires_at timestamptz,
    add constraint codelist_mandate_binding check (mandate_hash is null or
      (basis='FIRST_API_LOT' and api_pin is not null and api_batch is not null and api_profile_hash is not null
       and profile_id is not null and expires_at is not null));
create index codelist_evidence_pin on ouf_onboarding.codelist_preliminary
    (tenant_id,practice_id,verification_pin) where attestation is not null;
create index codelist_api_pin on ouf_onboarding.codelist_preliminary
    (tenant_id,profile_id) where mandate_hash is not null;
alter table ouf_onboarding.csv_revision add column proposal_hash char(71);
