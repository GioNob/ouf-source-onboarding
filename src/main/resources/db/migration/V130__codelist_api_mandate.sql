-- The batch is reusable. Keep the precise delegation alongside the immutable request digest.
alter table ouf_onboarding.codelist_preliminary
    add column api_mandate_ref uuid,
    add column api_mandate_generation bigint,
    add constraint codelist_original_mandate check (
        (api_mandate_ref is null and api_mandate_generation is null) or
        (mandate_hash is not null and api_mandate_ref is not null and
         api_mandate_generation is not null and api_mandate_generation > 0));
