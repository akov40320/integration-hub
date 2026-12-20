alter table tasks
    add column correction_of uuid references tasks(id),
    add column rejection text,
    add column unreadable boolean not null default false,
    add column deferred_until timestamptz,
    add column defer_reason text,
    add column revision bigint not null default 0,
    drop constraint tasks_status_check,
    drop constraint consistent_schedule,
    add constraint valid_status check (status in ('QUEUED','ACCEPTED','REJECTED','ISSUED')),
    add constraint valid_rejection check ((status='REJECTED') = (rejection is not null)),
    add constraint valid_deferral check (
        (deferred_until is null) = (defer_reason is null)
        and (defer_reason is null or length(trim(defer_reason)) between 1 and 500)
    ),
    add constraint consistent_schedule check (
        (status in ('ISSUED','REJECTED') and not discrepancy and not unreadable) = (next_action is null)
        and (next_action is null) = (next_at is null)
        and (active_attempt is null) = (locked_until is null)
        and (active_attempt is null or next_action='CHECK')
        and (next_action is distinct from 'SEND' or (status='QUEUED' and not discrepancy and not unreadable))
    );

alter table history add column note text, add column deadline timestamptz;
create table unreadable_messages (
    id bigint generated always as identity primary key,
    task_id uuid references tasks,
    received_at timestamptz not null default clock_timestamp(),
    raw_body bytea not null
);

-- Queue membership is computed at read time, even while the worker is down.
create view task_overview as
select t.*,
       case when unreadable then 'UNREADABLE'
            when discrepancy then 'CONFLICT'
            when status in ('ISSUED','REJECTED') then null
            when failures>=3 then 'FAILURES'
            when created_at<=now()-interval '5 minutes' then 'WAITING'
            when deferred_until is not null then 'FOLLOW_UP'
       end as problem,
       coalesce(deferred_until>now(),false) as deferred
from tasks t;

create index tasks_owner_date on tasks(owner_id,created_at desc);
create index tasks_report on tasks(issued_at desc) where status='ISSUED';
create index corrections on tasks(correction_of) where correction_of is not null;
