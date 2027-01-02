-- D-155 / D-174. Preserve counters, generations and command keys. A threshold only raises attention.
alter table ouf_onboarding.discovery_run
  drop constraint discovery_run_attempts_check, add check (attempts >= 0);
alter table ouf_onboarding.protected_log_export_job
  drop constraint protected_log_export_job_attempts_check, add check (attempts >= 0);
alter table ouf_onboarding.managed_value_map_preparation
  drop constraint managed_value_map_preparation_attempts_check, add check (attempts >= 0);
alter table ouf_onboarding.managed_onboarding_review drop constraint managed_review_legacy_attempt_limit;

update ouf_onboarding.managed_value_map_preparation
set phase='RETRY_WAIT',next_at=coalesce(next_at,clock_timestamp()),last_code='ONB_DATATYPE_LOOKUP_UNAVAILABLE',last_status=503
where phase='EXHAUSTED' and last_code='ONB_VALUE_MAP_RETRY_EXHAUSTED';
update ouf_onboarding.protected_log_export_job
set state='RETRY_WAIT', completed_at=null, next_attempt_at=greatest(next_attempt_at,clock_timestamp())
where state='FAILED' and error_code in ('THS_EXPORT_LEASE_EXHAUSTED','THS_LOG_EXPORT_FAILED');
-- Old claims which reached the threshold before DELETE retained their fence.
-- PAUSED rows without it may be custody conflicts or permanent refusals.
update ouf_onboarding.staging_journal set state='DELETING',fence=null
where state='PAUSED' and fence is not null and (attempts>=128 or deadline<=next_at);
update ouf_onboarding.managed_onboarding_review
set readiness_phase='PAUSED'
where readiness_phase='EXHAUSTED' and readiness_last_code ~
  '^ONB_READINESS_(DEPENDENCY_(UNAVAILABLE|408|425|429|5[0-9]{2})|CAPACITY_PAUSED|INTERRUPTED)$';
update ouf_onboarding.csv_term_plan
set reason='WAITING',retry_at=clock_timestamp(),
    document=document || jsonb_build_object('reason','WAITING','retryAt',clock_timestamp(),'alertOpen',true)
where reason='RETRY_EXHAUSTED' and state in ('PREPARING','REFRESHING','PUBLISHING');

-- As for visibility, derive one current signal from each durable owner row. No tokens,
-- staging paths, diagnostic text or per-attempt incident copies. Success removes the signal.
create view ouf_onboarding.wait_attention as
select 'DISCOVERY'::text as operation,discovery_run_id as work_id,attempts,coalesce(retry_at,lease_until) as next_at
from ouf_onboarding.discovery_run
where status in ('READY','RUNNING','RETRY_WAIT') and (attempts>=max_attempts or created_at<=now()-interval '24 hours')
union all
select 'LOG_EXPORT',export_id,attempts,next_attempt_at from ouf_onboarding.protected_log_export_job
where state in ('READY','RUNNING','RETRY_WAIT') and (attempts>=5 or created_at<=now()-interval '24 hours')
union all
select 'PROFILE',job_id,attempts,next_attempt_at from ouf_onboarding.file_profile_job
where state in ('READY','RUNNING','RETRY_WAIT') and (attempts>=5 or created_at<=now()-interval '24 hours')
union all
select 'VALUE_MAP',onboarding_version_id,attempts,next_at from ouf_onboarding.managed_value_map_preparation
where phase in ('CHECKING','RETRY_WAIT') and (attempts>=128 or deadline<=now())
union all
select 'READINESS',challenge_id,readiness_attempts,readiness_next_at from ouf_onboarding.managed_onboarding_review
where readiness_phase in ('PAUSED','CHECKING_COMPATIBILITY','CHECKING_IDENTITY','ACTIVATING')
  and (readiness_attempts>=128 or readiness_started_at<=now()-interval '24 hours')
union all
select 'STAGING',md5(staging_ref)::uuid,attempts,next_at from ouf_onboarding.staging_journal
where state='DELETING' and (attempts>=128 or deadline<=now())
union all
select 'TERM_PLAN',plan_id,(document->>'attempt')::integer,retry_at from ouf_onboarding.csv_term_plan
where reason='WAITING' and (document->>'alertOpen'='true' or (document->>'since')::timestamptz<=now()-interval '24 hours');

create or replace view ouf_onboarding.csv_open_data_attention as
select tenant_id,source_id,phase,first_at,attempts,waiting,blocked,
       (blocked or attempts>=128 or first_at+interval '24 hours'<=clock_timestamp()) as alert,
       journal->'state'->'waiting' as impact
from ouf_onboarding.csv_open_data
where blocked or attempts>=128 or waiting is not null or first_at+interval '24 hours'<=clock_timestamp() or journal->'state'->'waiting'->>'code' is not null;
