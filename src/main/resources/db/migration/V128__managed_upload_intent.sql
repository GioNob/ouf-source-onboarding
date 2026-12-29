-- THS binds the exact choice before forwarding. Registration commits the asset and receipt together.
alter table ouf_onboarding.managed_file_handoff
  add column upload_intent text check (upload_intent ~ '^sha256:[0-9a-f]{64}$');

-- The MCP handoff remains PENDING across choices. Only the currently bound
-- attempt may commit, including when a second choice has identical bytes.
alter table ouf_onboarding.managed_file_handoff
  add column upload_attempt uuid unique,
  add column upload_generation bigint not null default 0,
  add column upload_phase text not null default 'NOT_STARTED'
    check (upload_phase in ('NOT_STARTED','IN_PROGRESS','UNKNOWN','REJECTED')),
  add column direct_upload boolean not null default false;

-- Each page belongs to an immutable CSV profile or to the spatial conversion
-- of the asset itself. Never join these pages on ordinary profile reads.
create table ouf_onboarding.file_isolation_page (
  asset_id uuid not null references ouf_onboarding.managed_file_asset on delete cascade,
  profile_id uuid references ouf_onboarding.file_profile on delete cascade,
  page_start integer not null check (page_start>=0 and page_start%50=0),
  total integer not null check (total>page_start),
  items jsonb not null check (jsonb_array_length(items)=least(total-page_start,50)),
  unique nulls not distinct (asset_id,profile_id,page_start)
);

-- Preserve evidence from earlier profiles without rewriting their immutable content.
with details as (
  select p.asset_id,p.profile_id,0 as layer_order,i.key::bigint as position,
         jsonb_build_object('row',i.key::bigint+1,'reason',i.value) as item
  from ouf_onboarding.file_profile p join ouf_onboarding.managed_file_asset a using(asset_id)
  cross join lateral jsonb_each_text(p.metadata->'isolatedRows') i
  where a.status<>'EXPIRED' and p.format='CSV'
  union all
  select s.asset_id,null,l.ordinality,i.ordinality,
         i.value || jsonb_build_object('layer',l.value->>'layer')
  from ouf_onboarding.spatial_table s join ouf_onboarding.managed_file_asset a using(asset_id)
  cross join lateral jsonb_array_elements(s.origin->'layers') with ordinality l
  cross join lateral jsonb_array_elements(l.value->'issues') with ordinality i
  where a.status<>'EXPIRED'
), numbered as (
  select *,row_number() over (partition by asset_id,profile_id order by layer_order,position)-1 as n,
         count(*) over (partition by asset_id,profile_id) as total from details
)
insert into ouf_onboarding.file_isolation_page(asset_id,profile_id,page_start,total,items)
  select asset_id,profile_id,50*(n/50),total,jsonb_agg(item order by n)
  from numbered group by asset_id,profile_id,n/50,total;

create function ouf_onboarding.expire_file_isolations() returns trigger language plpgsql as $$
begin
  delete from ouf_onboarding.file_isolation_page where asset_id=new.asset_id;
  return new;
end $$;
create trigger file_isolation_expiry after update of status on ouf_onboarding.managed_file_asset
  for each row when (new.status='EXPIRED' and old.status<>'EXPIRED')
  execute function ouf_onboarding.expire_file_isolations();

-- Commit before PUT, independently of any surrounding transaction. The
-- registration and cleanup paths serialize on THIS row, never across I/O.
create table ouf_onboarding.staging_journal (
  staging_ref text primary key,
  state text not null default 'WRITING' check (state in ('WRITING','DELETING','PAUSED','DELETED')),
  next_at timestamptz not null,
  deadline timestamptz not null,
  attempts integer not null default 0,
  fence uuid
);
create index staging_journal_due on ouf_onboarding.staging_journal(next_at)
  where state in ('WRITING','DELETING');

create function ouf_onboarding.consume_staging_write() returns trigger language plpgsql as $$
declare phase text;
begin
  select state into phase from ouf_onboarding.staging_journal
    where staging_ref=new.staging_ref for update;
  if found then
    if phase <> 'WRITING' then raise exception 'STAGING_WRITE_CLOSED'; end if;
    delete from ouf_onboarding.staging_journal where staging_ref=new.staging_ref;
  end if;
  return new;
end $$;
create trigger consume_staging_write before insert or update of staging_ref on ouf_onboarding.managed_file_asset
  for each row execute function ouf_onboarding.consume_staging_write();
