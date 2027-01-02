-- The uploaded file of a finished CSV practice, from the end of its run to its deletion here (D-197). One row per
-- practice, never deleted. It exists only for a practice whose lot was authorized. A file never approved has none.
--
--   WAITING --UDP keeps the same bytes--> CONFIRMED --safety time passed, still true--> DELETING --bytes removed--> DELETED
--      ^                                      |
--      +-----------no longer true-------------+
--
-- DELETING is committed before the storage is touched. After a crash the bytes may be there or not: the same step is
-- repeated and nothing goes back. No state needs a person: every failure moves only next_at.
create table ouf_onboarding.csv_staging_cleanup (
  practice_id uuid primary key references ouf_onboarding.csv_execution,
  state text not null default 'WAITING' check (state in ('WAITING','CONFIRMED','DELETING','DELETED')),
  delete_after timestamptz,
  deleted_at timestamptz,
  next_at timestamptz not null default clock_timestamp(),
  failures int not null default 0 check (failures between 0 and 1000),
  -- NEEDED: somebody can still read the file. PENDING and MISMATCH: what UDP answered. The others: no valid answer.
  waiting_reason text check (waiting_reason in
    ('NEEDED','PENDING','MISMATCH','DATABASE','ACCESS','SERVICE','CONFIGURATION')),
  fence uuid,
  lease_until timestamptz,
  check ((fence is null)=(lease_until is null)),
  check ((state='WAITING')=(delete_after is null)),
  check ((state='DELETED')=(deleted_at is not null))
);
create index csv_staging_cleanup_due on ouf_onboarding.csv_staging_cleanup(next_at,practice_id) where state<>'DELETED';

create function ouf_onboarding.guard_csv_staging_cleanup() returns trigger language plpgsql as $$
begin
  if tg_op='DELETE' or new.practice_id<>old.practice_id or old.state='DELETED' then
    raise exception 'CSV_STAGING_CLEANUP_IMMUTABLE';
  end if;
  if old.state<>new.state and (old.state,new.state) not in (('WAITING','CONFIRMED'),('CONFIRMED','WAITING'),
      ('CONFIRMED','DELETING'),('DELETING','DELETED'))
      or old.state='CONFIRMED' and new.state='DELETING' and old.delete_after>clock_timestamp() then
    raise exception 'CSV_STAGING_CLEANUP_TRANSITION_INVALID';
  end if;
  return new;
end $$;
create trigger csv_staging_cleanup_guard before update or delete on ouf_onboarding.csv_staging_cleanup
  for each row execute function ouf_onboarding.guard_csv_staging_cleanup();
