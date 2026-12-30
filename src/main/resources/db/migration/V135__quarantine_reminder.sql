-- Read the owner's live heads, never the history of loads. A refusal on the
-- current draft takes precedence over a previous receipt for that revision.
create view ouf_onboarding.csv_quarantine_open as
select p.tenant_id,p.issuer,p.subject_id,p.source_id,p.practice_id,p.asset_id,
       case when f.practice_id is null then w.challenge_id end challenge_id,
       f.practice_id is not null refused,
       coalesce(f.recorded_at,o.recorded_at) since,
       case when f.practice_id is null then o.held_rows else (f.outcome::jsonb->>'held')::int end held,
       case when f.practice_id is null then o.counts::jsonb->'codes' else f.outcome::jsonb->'reasons' end reasons
from ouf_onboarding.csv_practice p
join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.source_id=p.source_id
join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
join ouf_onboarding.source s on s.source_id=p.source_id and s.owner_ref=p.subject_id and s.status<>'DISABLED'
join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id and a.status='PROFILED'
    and a.uploaded_by=p.subject_id and a.tenant_id=p.tenant_id
left join ouf_onboarding.csv_execution x on x.practice_id=p.practice_id
left join ouf_onboarding.csv_row_refusal f on f.practice_id=p.practice_id and f.draft_version=t.version
-- A verification in flight cannot clear the last measured outcome. A new
-- outcome with zero held rows, on the other hand, supersedes it.
left join lateral (
  select revision,held_rows,counts,recorded_at from ouf_onboarding.csv_row_outcome
  where practice_id=p.practice_id and revision<=t.revision order by revision desc limit 1
) o on true
left join lateral (
  select r.challenge_id from ouf_onboarding.csv_review r
  join ouf_onboarding.approval_challenge c using(challenge_id)
  where r.practice_id=p.practice_id and r.revision=t.revision and r.revision=o.revision and r.review_version<=t.version
    and c.status<>'INVALIDATED'
  order by r.review_version desc limit 1
) w on true
where v.state in ('DRAFT','ACTIVE') and t.phase not in ('REJECTED','CURRENT')
  and coalesce(x.incident,'') not in ('SUPERSEDED','BASE_CHANGED')
  and case when f.practice_id is null then o.held_rows>0 else (f.outcome::jsonb->>'held')::int>0 end;

-- D-201 excludes work still in progress. V102 remains in charge of all
-- other protections and of the full notice period once processing ends.
alter function ouf_onboarding.uploaded_file_protection(uuid,text) rename to uploaded_file_protection_v102;
create function ouf_onboarding.uploaded_file_protection(file uuid,standard text) returns text language sql stable as $$
  select coalesce(ouf_onboarding.uploaded_file_protection_v102(file,standard),
    case when exists(select from ouf_onboarding.csv_quarantine_open q where q.asset_id=file) then 'PROCESSING' end)
$$;

-- Monthly envelopes carry no data and grant no access. Render only after
-- current authorization, including on an external retry.
create table ouf_onboarding.quarantine_reminder (
  notice_id uuid primary key default gen_random_uuid(),
  tenant_id text not null, issuer text not null, subject_id text not null,
  period date not null check(extract(day from period)=1),
  unique(tenant_id,issuer,subject_id,period),
  created_at timestamptz not null default clock_timestamp(),
  ths_at timestamptz,
  state text not null default 'PENDING' check(state in ('PENDING','DELIVERED','WITHHELD','BLOCKED','EXHAUSTED')),
  next_at timestamptz not null default clock_timestamp(),
  fence uuid, lease_until timestamptz, started_at timestamptz,
  attempts int not null default 0 check(attempts between 0 and 128),
  payload_hash text, delivered_at timestamptz, dependency text,
  session_no bigint not null default 1, cumulative_attempts bigint not null default 0,
  check((fence is null)=(lease_until is null)),
  check((state='DELIVERED')=(delivered_at is not null))
);
create index quarantine_reminder_due on ouf_onboarding.quarantine_reminder(next_at,notice_id) where state in ('PENDING','EXHAUSTED');

create table ouf_onboarding.quarantine_reminder_event (
  event_id bigint generated always as identity primary key,
  notice_id uuid not null references ouf_onboarding.quarantine_reminder,
  recorded_at timestamptz not null default clock_timestamp(),
  event text not null, attempts int not null, session_no bigint not null, cumulative_attempts bigint not null
);
create trigger quarantine_reminder_event_immutable before update or delete on ouf_onboarding.quarantine_reminder_event
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

create function ouf_onboarding.record_quarantine_reminder() returns trigger language plpgsql as $$
begin
  if tg_op='UPDATE' and (new.ths_at,new.state,new.fence,new.next_at) is not distinct from
      (old.ths_at,old.state,old.fence,old.next_at) then return null; end if;
  insert into ouf_onboarding.quarantine_reminder_event(notice_id,event,attempts,session_no,cumulative_attempts)
    values(new.notice_id,case
      when tg_op='INSERT' and new.ths_at is not null then 'THS_AVAILABLE'
      when tg_op='INSERT' then 'PENDING'
      when new.ths_at is distinct from old.ths_at then 'THS_AVAILABLE'
      when new.session_no<>old.session_no then 'PROBE_CONFIRMED'
      when new.state<>old.state then new.state
      when new.state='EXHAUSTED' then 'PROBE'
      when new.fence is not null then 'CLAIMED'
      else 'PAUSED' end,new.attempts,new.session_no,new.cumulative_attempts);
  return null;
end $$;
create trigger quarantine_reminder_history after insert or update of ths_at,state,fence
  on ouf_onboarding.quarantine_reminder for each row execute function ouf_onboarding.record_quarantine_reminder();
