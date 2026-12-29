-- One private original per derived GeoPackage, under the asset's ownership and expiry.
create table ouf_onboarding.spatial_table (
  asset_id uuid primary key references ouf_onboarding.managed_file_asset(asset_id),
  original bytea not null check (octet_length(original) between 1 and 10485760),
  origin jsonb not null check (jsonb_typeof(origin) = 'object'
    and origin ?& array['reader','originalHash','format','layers','tableHash']
    and origin->>'format' in ('zip','gpkg')
    and jsonb_typeof(origin->'layers')='array'
    and jsonb_array_length(origin->'layers') between 1 and 64
    and origin->>'reader' = 'ouf.spatial-table.v1'
    and origin->>'originalHash' = 'sha256:' || encode(sha256(original),'hex'))
);

create function ouf_onboarding.guard_spatial_table() returns trigger language plpgsql as $$
begin
  if tg_op='INSERT' and exists (
    select from ouf_onboarding.managed_file_asset where asset_id=new.asset_id and media_type='application/geopackage+sqlite3'
      and status='STAGED' and tenant_id is not null and content_hash=new.origin->>'tableHash'
  ) then return new; end if;
  if tg_op='DELETE' and exists (
    select from ouf_onboarding.managed_file_asset where asset_id=old.asset_id and status='EXPIRED'
  ) then return old; end if;
  raise exception 'SPATIAL_TABLE_IMMUTABLE';
end $$;
create trigger spatial_table_guard before insert or update or delete on ouf_onboarding.spatial_table
  for each row execute function ouf_onboarding.guard_spatial_table();

-- D-201. Remove both the original and identifying labels in the same commit that expires the asset.
create function ouf_onboarding.expire_spatial_table() returns trigger language plpgsql as $$
begin
  delete from ouf_onboarding.spatial_table where asset_id=new.asset_id;
  return new;
end $$;
create trigger spatial_table_expiry after update of status on ouf_onboarding.managed_file_asset
  for each row when (new.status='EXPIRED' and old.status<>'EXPIRED')
  execute function ouf_onboarding.expire_spatial_table();
