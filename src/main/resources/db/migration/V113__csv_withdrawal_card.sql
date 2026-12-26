-- What the card showed to the person who withdrew the publication. Empty when nobody asked for it on the page.
alter table ouf_onboarding.csv_withdrawal_check add column card_hash text;
