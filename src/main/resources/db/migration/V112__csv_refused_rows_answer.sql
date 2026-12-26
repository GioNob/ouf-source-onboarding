-- A file whose rows are all copies of others has no card, and so no place for the question about its key. The person
-- answers on the page of the refused proposal: the next proposal on the same draft follows that answer.
-- A refusal is not a decision: the next proposal writes it again, with its counts.
delete from ouf_onboarding.csv_row_refusal;
alter table ouf_onboarding.csv_row_refusal
  add column answer text,            -- the choices of the person, or null before any answer
  add column versions text not null default '{}',
  add column outcome text not null;  -- counts and questions, as the caller reads them: column names, never values
-- That proposal may be the first one of the practice.
alter table ouf_onboarding.csv_row_choice drop constraint csv_row_choice_revision_check,
  add constraint csv_row_choice_revision_check check(revision>0);

create table ouf_onboarding.csv_row_answer_command (
  practice_id uuid references ouf_onboarding.csv_practice,
  command_key uuid, request_hash char(71) not null,
  state text not null check(state in ('ANSWERED','REFUSED')),
  entered integer not null check(entered>=0),
  primary key(practice_id,command_key)
);
