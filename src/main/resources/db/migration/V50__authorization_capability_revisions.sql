create table ouf_authorization.capability_revision (
    capability_id text not null references ouf_authorization.capability_registration(capability_id),
    revision bigint not null check (revision >= 2),
    previous_revision bigint generated always as (case when revision > 2 then revision - 1 end) stored,
    descriptor jsonb not null check (
        descriptor->>'capabilityId' is not distinct from capability_id
        and descriptor->'revision' is not distinct from to_jsonb(revision)
    ),
    registered_by text not null,
    registered_at timestamptz not null default transaction_timestamp(),
    primary key (capability_id, revision),
    foreign key (capability_id, previous_revision) references ouf_authorization.capability_revision(capability_id, revision)
);

create trigger capability_revision_immutable before update or delete on ouf_authorization.capability_revision
    for each row execute function ouf_authorization.reject_admin_history_mutation();

create view ouf_authorization.capability_descriptor_registry as
    select capability_id, 1::bigint as revision, owner_ref, descriptor, registered_by, registered_at
    from ouf_authorization.capability_registration
    union all
    select r.capability_id, r.revision, root.owner_ref, r.descriptor, r.registered_by, r.registered_at
    from ouf_authorization.capability_revision r
    join ouf_authorization.capability_registration root using (capability_id);
