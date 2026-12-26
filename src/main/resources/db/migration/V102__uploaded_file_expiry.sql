-- An uploaded file that nobody approves expires (D-201). One row per file, never deleted: with the owner and the upload
-- date of the file it is the trace that remains, without any content.
--
--   WAITING --the notice period begins--> NOTIFIED --date passed, still not protected--> EXPIRING --object removed--> EXPIRED
--      ^                                     |
--      +---longer term, or file protected----+
--
-- Every file spends the whole notice period in NOTIFIED, also when the term is shortened or a protection ends late.
-- EXPIRING is committed together with the refusal of the file: from then on nobody can open, read or approve it, and
-- its values are erased here. The storage is touched only afterwards: a crash or an outage repeats the same step.
create table ouf_onboarding.uploaded_file_expiry (
  asset_id uuid primary key references ouf_onboarding.managed_file_asset,
  counted_from timestamptz not null,
  state text not null default 'WAITING' check (state in ('WAITING','NOTIFIED','EXPIRING','EXPIRED')),
  notice_at timestamptz,
  term_days int,
  reason text check (reason='NEVER_APPROVED'),
  expired_at timestamptz,
  deleted_at timestamptz,
  next_at timestamptz not null default clock_timestamp(),
  failures int not null default 0 check (failures between 0 and 1000),
  waiting_reason text check (waiting_reason in ('DATABASE','ACCESS','SERVICE','CONFIGURATION','PENDING')),
  fence uuid,
  lease_until timestamptz,
  check ((fence is null)=(lease_until is null)),
  check ((state='WAITING')=(notice_at is null)),
  check ((state in ('EXPIRING','EXPIRED'))=(expired_at is not null)),
  check ((expired_at is null)=(term_days is null) and (expired_at is null)=(reason is null)),
  check ((state='EXPIRED')=(deleted_at is not null))
);
create index uploaded_file_expiry_due on ouf_onboarding.uploaded_file_expiry(next_at,asset_id) where state<>'EXPIRED';

-- The files already here start from today, not from their upload.
insert into ouf_onboarding.uploaded_file_expiry(asset_id,counted_from)
  select asset_id,clock_timestamp() from ouf_onboarding.managed_file_asset where staging_ref ~ '^object://managed-files/';

create function ouf_onboarding.enroll_uploaded_file() returns trigger language plpgsql as $$
begin
  insert into ouf_onboarding.uploaded_file_expiry(asset_id,counted_from) values(new.asset_id,new.created_at);
  return null;
end $$;
create trigger managed_file_expiry_enrolled after insert on ouf_onboarding.managed_file_asset
  for each row when (new.staging_ref ~ '^object://managed-files/') execute function ouf_onboarding.enroll_uploaded_file();

create function ouf_onboarding.guard_uploaded_file_expiry() returns trigger language plpgsql as $$
begin
  if tg_op='DELETE' or old.state='EXPIRED' or (new.asset_id,new.counted_from)<>(old.asset_id,old.counted_from)
      or old.state='EXPIRING' and (new.expired_at,new.term_days,new.notice_at)<>(old.expired_at,old.term_days,old.notice_at) then
    raise exception 'UPLOADED_FILE_EXPIRY_IMMUTABLE';
  end if;
  if old.state<>new.state and (old.state,new.state) not in (('WAITING','NOTIFIED'),('NOTIFIED','WAITING'),
      ('NOTIFIED','EXPIRING'),('EXPIRING','EXPIRED'))
      or old.state='NOTIFIED' and new.state='EXPIRING' and old.notice_at+interval '7 days'>clock_timestamp()
      or old.state='NOTIFIED' and new.state='NOTIFIED' and new.notice_at<>old.notice_at then
    raise exception 'UPLOADED_FILE_EXPIRY_TRANSITION_INVALID';
  end if;
  return new;
end $$;
create trigger uploaded_file_expiry_guard before update or delete on ouf_onboarding.uploaded_file_expiry
  for each row execute function ouf_onboarding.guard_uploaded_file_expiry();

-- The term of each tenant is its last row. Without rows the default of the installation applies.
create table ouf_onboarding.uploaded_file_term (
  tenant_id text not null,
  version int not null check (version>0),
  previous_days int not null check (previous_days>0),
  days int not null check (days>0 and days<>previous_days),
  changed_by text not null check (btrim(changed_by)<>''),
  issuer text not null,
  authentication_context_ref text not null,
  command_key uuid not null,
  changed_at timestamptz not null default clock_timestamp(),
  primary key (tenant_id,version),
  unique (tenant_id,command_key)
);
create trigger uploaded_file_term_immutable before update or delete on ouf_onboarding.uploaded_file_term
  for each row execute function ouf_onboarding.reject_api_unit_mutation();

-- An expired file stays expired: no late quarantine, release or profile brings it back.
alter table ouf_onboarding.managed_file_asset drop constraint managed_file_asset_status_check,
  add constraint managed_file_asset_status_check check (status in ('STAGED','PROFILED','QUARANTINED','EXPIRED'));
create function ouf_onboarding.guard_expired_file() returns trigger language plpgsql as $$
begin
  if old.status='EXPIRED' and new.status<>'EXPIRED' or old.status<>'EXPIRED' and new.status='EXPIRED' and not exists(
      select from ouf_onboarding.uploaded_file_expiry where asset_id=new.asset_id and state='EXPIRING') then
    raise exception 'UPLOADED_FILE_EXPIRY_TRANSITION_INVALID';
  end if;
  return new;
end $$;
create trigger managed_file_expired_terminal before update of status on ouf_onboarding.managed_file_asset
  for each row execute function ouf_onboarding.guard_expired_file();

create index onboarding_version_file on ouf_onboarding.onboarding_version
  ((configuration#>>'{extractionProfile,selection,assetId}'));
create index onboarding_version_staging on ouf_onboarding.onboarding_version
  ((configuration#>>'{extractionProfile,runtime,stagingRef}'));

create function ouf_onboarding.uploaded_file_versions(file uuid) returns setof uuid language sql stable as $$
  select v.onboarding_version_id from ouf_onboarding.onboarding_version v
    where v.configuration#>>'{extractionProfile,selection,assetId}'=file::text
  union select v.onboarding_version_id from ouf_onboarding.managed_file_asset a join ouf_onboarding.onboarding_version v
    on v.configuration#>>'{extractionProfile,runtime,stagingRef}'=a.staging_ref where a.asset_id=file
  union select p.practice_id from ouf_onboarding.csv_practice p where p.asset_id=file
$$;

-- Why the content must stay, or null. standard: the retention declared by a plain upload. Any other one is a constraint.
create function ouf_onboarding.uploaded_file_protection(file uuid,standard text) returns text language sql stable as $$
  select case
    when a.retention_ref<>standard then 'RETENTION'
    when exists(select from ouf_onboarding.uploaded_file_versions(file) x(id)
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.id
        where v.state in ('APPROVED','ACTIVE','SUPERSEDED') or exists(select from ouf_onboarding.approval_decision d
          where d.onboarding_version_id=v.onboarding_version_id and d.decision='APPROVE')) then 'APPROVED'
    when exists(select from ouf_onboarding.file_profile_job j where j.asset_id=file and j.state in ('READY','RUNNING','RETRY_WAIT'))
      or exists(select from ouf_onboarding.csv_practice p
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
        join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
        where p.asset_id=file and t.phase='VERIFYING') then 'PROCESSING'
    when exists(select from ouf_onboarding.managed_file_asset o
        where o.staging_ref=a.staging_ref and o.asset_id<>file and o.status<>'EXPIRED')
      or exists(select from ouf_onboarding.uploaded_file_versions(file) x(id)
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.id
        where v.state not in ('REJECTED','REVOKED') and not exists(select from ouf_onboarding.managed_file_effective_binding b
          where b.asset_id=file and b.source_id=v.source_id)) then 'CITED'
    end
  from ouf_onboarding.managed_file_asset a where a.asset_id=file
$$;

-- Profiles stay immutable, with one exception: the values of an expired file can only be emptied.
create or replace function ouf_onboarding.reject_file_profile_change() returns trigger language plpgsql as $$
declare
  units text;
begin
  if tg_op='UPDATE' and not old.codelist_protected and new.codelist_protected then
    old.codelist_protected := true;
    if new is not distinct from old then return new; end if;
  end if;
  if tg_op='UPDATE' and not old.codelist_protected and exists(select from ouf_onboarding.managed_file_asset
      where asset_id=old.asset_id and status='EXPIRED') then
    new := old;
    new.redacted_sample := '[]';
    new.distinct_cell_values := null;
    foreach units in array array['layers','sheets'] loop
      if jsonb_typeof(new.metadata->units)='array' then
        new.metadata := jsonb_set(new.metadata,array[units],coalesce((select jsonb_agg(item-'sample' order by n)
          from jsonb_array_elements(new.metadata->units) with ordinality as u(item,n)),'[]'::jsonb));
      end if;
    end loop;
    return new;
  end if;
  raise exception using errcode='23001', message='file_profile is immutable';
end $$;

create function ouf_onboarding.guard_codelist_profile_values() returns trigger language plpgsql as $$
begin
  if tg_op='DELETE' and exists(select from ouf_onboarding.file_profile p join ouf_onboarding.managed_file_asset a using(asset_id)
      where p.profile_id=old.profile_id and a.status='EXPIRED') then return old; end if;
  raise exception 'ONB_API_UNIT_IMMUTABLE' using errcode='integrity_constraint_violation';
end $$;
drop trigger codelist_profile_values_immutable on ouf_onboarding.codelist_profile_values;
create trigger codelist_profile_values_immutable before update or delete on ouf_onboarding.codelist_profile_values
  for each row execute function ouf_onboarding.guard_codelist_profile_values();
