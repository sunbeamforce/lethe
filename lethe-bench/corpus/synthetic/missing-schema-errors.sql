-- sqlstate: exact
-- A name in a schema that does not exist: DDL says the schema does not exist (3F000), reading or changing rows says the relation does not exist (42P01)
create table ms_t (a int);
drop table "nosch"."t";
drop table if exists "nosch"."t";
alter table "nosch"."t" add column x int;
alter table if exists "nosch"."t" add column x int;
truncate "nosch"."t";
drop index "nosch"."i";
drop view "nosch"."v";
drop sequence "nosch"."s";
comment on table "nosch"."t" is 'x';
comment on column "nosch"."t"."c" is 'x';
create index ms_i on "nosch"."t" (a);
grant select on "nosch"."t" to public;
revoke select on "nosch"."t" from public;
select * from "nosch"."t";
insert into "nosch"."t" values (1);
update "nosch"."t" set a = 1;
delete from "nosch"."t";
copy "nosch"."t" to stdout;
lock table "nosch"."t";
create table "nosch"."t" (a int);
drop table "nosch"."t", ms_t;
select count(*) from ms_t;
-- a foreign key may list the referenced columns in another order than the unique constraint
create table fk_o (a int, b int, unique (b, a));
create table fk_c (x int, y int, foreign key (x, y) references fk_o (a, b));
insert into fk_o values (1, 2);
insert into fk_c values (1, 2);
insert into fk_c values (2, 1);
delete from fk_o;
update fk_o set a = 5;
select count(*) from fk_c;
