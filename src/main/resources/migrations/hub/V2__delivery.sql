alter table tasks
    add column active_attempt uuid,
    add column locked_until timestamptz,
    add column failures integer not null default 0,
    add column discrepancy boolean not null default false,
    drop constraint tasks_check1,
    add constraint consistent_schedule check (
        (status='ISSUED' and not discrepancy) = (next_action is null)
        and (next_action is null) = (next_at is null)
        and (active_attempt is null) = (locked_until is null)
        and (active_attempt is null or next_action='CHECK')
        and (next_action is distinct from 'SEND' or (status='QUEUED' and not discrepancy))
    );

alter table history add column actor text not null default 'system';
alter table history add column external_version bigint;
create index task_history on history(task_id,id);

-- A stable notification ID belongs to one immutable external result.
create table received_results (
    event_id uuid primary key,
    task_id uuid not null references tasks,
    number bigint not null unique,
    issued_at timestamptz not null,
    unique(task_id)
);
insert into received_results(event_id,task_id,number,issued_at)
select distinct on (t.id) h.correlation_id,t.id,t.document_number,t.issued_at
from tasks t join history h on t.id=h.task_id
where t.status='ISSUED' and h.kind='CALLBACK_APPLIED' and h.correlation_id is not null
order by t.id,h.id;
