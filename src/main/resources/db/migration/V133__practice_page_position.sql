-- OPEN.after identifies the last visible practice, independently of its credentials.
alter table ouf_onboarding.api_conversation
    add column page_ref uuid not null default gen_random_uuid() unique;

-- Private positions of nonempty preview pages. No cell values or browser credentials.
create table ouf_onboarding.csv_open_data_preview (
    tenant_id text not null,
    source_id text not null,
    card_hash text not null,
    part text not null check (part in ('FILE','HELD')),
    page_hash text not null,
    page_cursor text check (length(page_cursor) between 1 and 4096),
    row_ids uuid[] not null check (cardinality(row_ids) between 1 and 50),
    primary key (tenant_id,source_id,card_hash,part,page_hash),
    foreign key (tenant_id,source_id) references ouf_onboarding.csv_open_data on delete cascade
);
create index csv_open_data_preview_rows on ouf_onboarding.csv_open_data_preview using gin (row_ids);

create function ouf_onboarding.forget_open_data_preview() returns trigger language plpgsql as $$
begin
    delete from ouf_onboarding.csv_open_data_preview
        where tenant_id=old.tenant_id and source_id=old.source_id;
    return new;
end;
$$;
create trigger csv_open_data_preview_expiry after update of journal on ouf_onboarding.csv_open_data
    for each row when ((old.journal->>'prepareId') is distinct from (new.journal->>'prepareId'))
    execute function ouf_onboarding.forget_open_data_preview();
