-- Local ordering fence. Semantic generation identifiers are opaque.
create table ouf_onboarding.csv_catalog_epoch (
  tenant_id text primary key,
  epoch bigint not null default 0
);
insert into ouf_onboarding.csv_catalog_epoch(tenant_id)
  select distinct tenant_id from ouf_onboarding.csv_practice;

-- Recover already committed V68 revisions without resetting their original time window.
insert into ouf_onboarding.api_fetch_recovery(tenant_id,binding_ref,resource_key,started_at,deadline,retry_at)
select r.tenant_id,'csv-assessment-v1',r.practice_id::text||':'||r.revision,t.recorded_at,
       t.recorded_at+interval '24 hours',clock_timestamp()
from ouf_onboarding.csv_revision r
join ouf_onboarding.onboarding_version v on v.onboarding_version_id=r.practice_id
join ouf_onboarding.csv_transition t on t.practice_id=r.practice_id and t.version=r.expected_version
where t.phase='VERIFYING' and v.lock_version=t.version and v.state='DRAFT'
  and not exists(select from ouf_onboarding.csv_receipt c where (c.practice_id,c.revision)=(r.practice_id,r.revision))
  and not exists(select from ouf_onboarding.csv_reconcile c where (c.practice_id,c.revision)=(r.practice_id,r.revision))
on conflict do nothing;

create index csv_assessment_due on ouf_onboarding.api_fetch_recovery(tenant_id,retry_at,incident_id)
  where binding_ref='csv-assessment-v1' and not paused;
