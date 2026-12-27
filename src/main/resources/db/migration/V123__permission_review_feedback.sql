-- A correction closes the proposal as REJECTED. Only the terminal transition can attach feedback.
alter table ouf_authorization.permission_proposal add column review_feedback jsonb
 check (review_feedback is null or (state='REJECTED' and (change_payload->>'operation') is not distinct from 'INSTALL_CSV_POLICY'
   and jsonb_typeof(review_feedback)='object' and jsonb_typeof(review_feedback->'entry') is not distinct from 'number'
   and jsonb_typeof(review_feedback->'comment') is not distinct from 'string'
   and (review_feedback->>'entry')::int between 1 and jsonb_array_length(change_payload->'entries')
   and length(review_feedback->>'comment') between 1 and 1000));

create or replace function ouf_authorization.protect_permission_proposal() returns trigger language plpgsql as $$
begin
 if TG_OP='DELETE' then raise exception 'permission proposal history is append-only'; end if;
 if OLD.state <> 'PENDING' or NEW.state not in ('PUBLISHED','REJECTED') or NEW.revision<>OLD.revision+1
 or (to_jsonb(NEW)-array['state','revision','decided_by','final_policy_ref','review_feedback']) is distinct from
    (to_jsonb(OLD)-array['state','revision','decided_by','final_policy_ref','review_feedback'])
 then raise exception 'permission proposal is immutable'; end if;
 return NEW;
end $$;
