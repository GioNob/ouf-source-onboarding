-- OPEN.after is a UUID. The last inspected practice may be invisible to its owner.
-- Keep its opaque position independent of practice and credential identifiers.
alter table ouf_onboarding.api_conversation
    add column page_ref uuid not null default gen_random_uuid() unique;
