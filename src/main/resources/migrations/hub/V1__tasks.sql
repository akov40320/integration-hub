create table tasks (
    id uuid primary key,
    owner_id text not null,
    request_key uuid not null,
    title text not null,
    content text not null,
    created_at timestamptz not null default now(),
    status text not null default 'QUEUED' check (status in ('QUEUED','ACCEPTED','ISSUED')),
    next_action text default 'SEND' check (next_action in ('SEND','CHECK')),
    next_at timestamptz default now(),
    external_version bigint not null default 0,
    document_number bigint unique,
    issued_at timestamptz,
    unique (owner_id, request_key),
    check ((status='ISSUED') = (document_number is not null and issued_at is not null)),
    check ((status='ISSUED') = (next_action is null))
);
create index pending on tasks(next_at) where next_action is not null;
create table history (
    id bigint generated always as identity primary key,
    task_id uuid not null references tasks,
    at timestamptz not null default clock_timestamp(),
    kind text not null,
    correlation_id uuid
);
