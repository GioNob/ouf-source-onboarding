-- Only the original pair crosses the lot-grants boundary.
alter table ouf_onboarding.csv_execution add column technical text;
alter table ouf_onboarding.csv_proof_history add column technical text;

-- A V83 renewal may already have replaced the pair. Recover the first issued
-- pair and force a fresh verification before accepting another effect.
with original as (
  select distinct on (practice_id) practice_id,pair from ouf_onboarding.csv_proof_history
  where pair is not null order by practice_id,proof_generation
)
update ouf_onboarding.csv_execution x set pair=o.pair
from original o where x.practice_id=o.practice_id and x.pair is distinct from o.pair;

-- V1 already freezes the THS decision, including consent_until.
create function ouf_onboarding.csv_freeze_pair() returns trigger language plpgsql as $$
begin
  if old.pair is not null and (new.pair,new.request_body) is distinct from (old.pair,old.request_body)
  then raise exception 'CSV_GRANT_IMMUTABLE'; end if;
  return new;
end $$;
create trigger csv_freeze_pair before update of pair,request_body on ouf_onboarding.csv_execution
  for each row execute function ouf_onboarding.csv_freeze_pair();
