-- Reject existing ambiguity too. A restart cannot assign a second execution to a run.
alter table ouf_onboarding.csv_execution
  add column ingestion_run_id uuid generated always as
    ((pair::jsonb #>> '{command,lot,ingestionRunId}')::uuid) stored,
  add constraint csv_execution_run_unique unique(ingestion_run_id),
  add constraint csv_execution_run_bound check (pair is null or
    (ingestion_run_id is not null and
     (pair::jsonb #> '{command,lot}') is not distinct from (pair::jsonb #> '{grant,lot}') and
     (pair::jsonb #> '{command,lot}') is not distinct from (request_body::jsonb -> 'lot')));
create index csv_practice_by_file on ouf_onboarding.csv_practice(staging_ref);
