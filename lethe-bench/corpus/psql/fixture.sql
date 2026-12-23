-- The objects the psql comparison looks at (plan M10 W4e). Run on the oracle and on Lethe before the commands.
create schema app;
create role psql_reader;
create type app.mood as enum ('sad', 'ok', 'happy');
create domain app.posint as integer check (value > 0);
create type app.pair as (a integer, b text);
create sequence app.seq1 start 10 increment 5;
create table app.customers (
  id integer generated always as identity primary key,
  name text not null,
  email varchar(120) unique,
  mood app.mood default 'ok',
  score app.posint,
  created timestamptz not null default now(),
  tags text[],
  note text collate "C"
);
create table app.orders (
  id bigserial primary key,
  customer_id integer not null references app.customers (id) on delete cascade,
  amount numeric(10, 2) not null check (amount >= 0),
  status text not null default 'new',
  placed date,
  constraint orders_status_chk check (status in ('new', 'paid', 'shipped'))
);
create index orders_customer_idx on app.orders (customer_id);
create index orders_placed_idx on app.orders (placed) where status = 'new';
create unique index customers_lower_name_idx on app.customers (lower(name));
create view app.order_totals as select customer_id, sum(amount) as total, count(*) as n from app.orders group by customer_id;
create materialized view app.big_orders as select * from app.orders where amount > 100;
create function app.double(x integer) returns integer language sql immutable as 'select x * 2';
create function app.greet(name text default 'world') returns text language plpgsql as $$ begin return 'hello ' || name; end $$;
create procedure app.noop() language sql as 'select 1';
create table app.parent_part (id integer, region text) partition by list (region);
create table app.part_eu partition of app.parent_part for values in ('eu');
create table app.part_us partition of app.parent_part for values in ('us');
comment on table app.customers is 'the customers';
comment on column app.customers.email is 'where we write to';
comment on function app.double(integer) is 'twice';
grant select on app.customers to psql_reader;
grant select (id, status) on app.orders to psql_reader;
create table plain (a integer, b text);
create extension citext;
create function app.trg() returns trigger language plpgsql as 'begin return new; end';
create trigger t_a before insert or update of status on app.orders for each row when (new.amount > 0) execute function app.trg();
create trigger t_b after delete on app.orders for each statement execute function app.trg();
create extension "hstore";
create extension "ltree";
create extension "tablefunc";
create extension "pg_trgm";
create extension "btree_gist";
create extension "btree_gin";
create extension "pgcrypto";
create extension "unaccent";
create extension "uuid-ossp";
create extension "pg_stat_statements";
create table app.inh_parent (id int not null, label text default 'x', constraint inh_chk check (id > 0));
create table app.inh_other (id int, note text);
create table app.inh_child (extra int) inherits (app.inh_parent);
create table app.inh_multi (z int) inherits (app.inh_parent, app.inh_other);
create table app.inh_grand () inherits (app.inh_child);
create foreign data wrapper app_fdw options (debug 'true');
create server app_srv foreign data wrapper app_fdw options (host 'db.example', port '5432');
create user mapping for postgres server app_srv options ("user" 'reader', password 'x');
comment on server app_srv is 'the reporting server';
grant usage on foreign server app_srv to psql_reader;
create foreign table app.ft_orders (id int not null, note text options (column_name 'n')) server app_srv options (schema_name 'remote', table_name 'orders');
comment on foreign table app.ft_orders is 'remote orders';
create table app.ri_full (id int, note text);
alter table app.ri_full replica identity full;
create table app.ri_index (id int not null, note text);
create unique index ri_index_id on app.ri_index (id);
alter table app.ri_index replica identity using index ri_index_id;
create table app.ri_nothing (id int primary key);
alter table app.ri_nothing replica identity nothing;
create table app.pub_t (id int primary key, note text);
create table app.pub_part (id int, v int) partition by range (id);
create table app.pub_part1 partition of app.pub_part for values from (0) to (100);
create publication app_pub for table app.pub_t, app.pub_part with (publish_via_partition_root = true);
create publication app_ins for table app.pub_t with (publish = 'insert, truncate');
create publication app_schema for tables in schema app;
comment on publication app_pub is 'the app publication';
create table app.pub_f (id int primary key, a int, b text);
create publication app_filter for table app.pub_f (id, a) where (id > 10);
create table app.drop_t (id int primary key, gone int, kept text, also_gone text, last int generated always as (id * 2) stored);
create index drop_t_kept on app.drop_t (kept);
alter table app.drop_t drop column gone;
alter table app.drop_t drop column also_gone;
