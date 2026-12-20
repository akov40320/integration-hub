-- Never discard earlier operations. Existing forks require manual investigation.
drop index corrections;
create unique index corrections on tasks(correction_of) where correction_of is not null;
alter table tasks add column manual_attempt uuid;
alter table history
    add column source text,
    add column prior_status text,
    add column prior_number bigint,
    add column prior_issued_at timestamptz,
    add column incoming_status text,
    add column incoming_number bigint,
    add column incoming_issued_at timestamptz,
    add column incoming_event uuid;
