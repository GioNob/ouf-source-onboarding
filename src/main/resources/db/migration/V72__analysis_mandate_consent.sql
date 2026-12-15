-- authenticated_at_ms is already mandatory on all three registries (V49/V56/V57).
-- Leave both new fields null for v2. No inference from snapshots or later logins.
alter table ouf_authorization.analysis_mandate
    add column acr text,
    add column amr text[],
    add check ((acr is null and amr is null) or
               (acr is not null and length(acr) between 1 and 512 and
                amr is not null and cardinality(amr) <= 16));

alter table ouf_authorization.analysis_mandate_api
    add column acr text,
    add column amr text[],
    add check ((acr is null and amr is null) or
               (acr is not null and length(acr) between 1 and 512 and
                amr is not null and cardinality(amr) <= 16));

alter table ouf_authorization.analysis_mandate_file_unit
    add column acr text,
    add column amr text[],
    add check ((acr is null and amr is null) or
               (acr is not null and length(acr) between 1 and 512 and
                amr is not null and cardinality(amr) <= 16));
