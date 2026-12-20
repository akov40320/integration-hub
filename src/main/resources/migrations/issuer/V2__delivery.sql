alter table notifications
    add column delivery_token uuid,
    add column failures integer not null default 0,
    add column deliveries integer not null default 0;
create index pending_notifications on notifications(next_at) where delivered_at is null;
create table simulation (
    singleton boolean primary key default true check(singleton),
    offline boolean not null default false,
    lose_next_reply boolean not null default false,
    delay_seconds int not null default 0 check(delay_seconds between 0 and 3600)
);
insert into simulation default values;
alter table operations add column delay_seconds int not null default 0;
