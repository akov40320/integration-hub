create table operations (
    id uuid primary key,
    title text not null,
    content text not null,
    accepted_at timestamptz not null default now()
);
create table documents (
    operation_id uuid primary key references operations,
    number bigint generated always as identity (start with 1001) unique,
    issued_at timestamptz not null default now()
);
create table execution_log (
    id bigint generated always as identity primary key,
    operation_id uuid not null references operations,
    executed_at timestamptz not null default clock_timestamp()
);
create table notifications (
    event_id uuid primary key,
    operation_id uuid unique not null references documents,
    next_at timestamptz default now(),
    delivered_at timestamptz
);
