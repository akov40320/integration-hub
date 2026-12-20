alter table operations add column rejected boolean not null default false;
alter table operations add column broken_notification boolean not null default false;
alter table simulation add column broken_notification boolean not null default false;
