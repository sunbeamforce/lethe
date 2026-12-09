-- sqlstate: exact
-- DDL that names a relation of the wrong kind fails with 42809
drop view if exists zv cascade;
drop sequence if exists zs;
drop table if exists zt cascade;
create table zt (id int);
create view zv as select * from zt;
create sequence zs;
create index on zv (id);
create index on zs (last_value);
create unique index on zv (id);
alter table zv add column x int;
alter table zs add column x int;
alter table zv drop column id;
truncate zv;
truncate zs;
drop table zv;
drop view zt;
drop sequence zt;
drop sequence zv;
comment on table zs is 'x';
alter view zt owner to current_user;
create index zt_i on zt (id);
select count(*) from zt;
