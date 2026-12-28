-- After V64.1, before V65. Same isolation as the four periodic V52 recovery keys.
-- A settled recovery row can disappear. Its probe generation must survive.
create table ouf_onboarding.row_periodic_probe (
  tenant_id text not null, source_id text not null,
  producer text not null check (producer in ('ONBOARDING','AUTHORIZATION')),
  operation text not null check (operation in ('INSTALLED','HEAD')),
  generation bigint not null check (generation > 0),
  primary key (tenant_id,source_id,producer,operation)
);
