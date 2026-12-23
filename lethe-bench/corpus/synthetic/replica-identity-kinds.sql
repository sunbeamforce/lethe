-- sqlstate: exact
-- REPLICA IDENTITY on views, materialized views, sequences, foreign tables, partitions.
drop foreign data wrapper if exists w cascade;
create table t1 (id int primary key);
create view v1 as select 1 a;
create materialized view m1 as select 1 a;
create sequence s1;
create foreign data wrapper w; create server s foreign data wrapper w;
create foreign table ft1 (id int) server s;
create table pt (id int) partition by range (id);
create table pt1 partition of pt for values from (0) to (10);
create type ty as (a int);
select relname, relkind, relreplident from pg_class where relnamespace = 'w'::regnamespace order by 1;
alter materialized view m1 replica identity full;
alter table m1 replica identity full;
alter table s1 replica identity full;
alter table v1 replica identity full;
alter table t1 replica identity full, replica identity using index t1_pkey;
select relreplident from pg_class where relname = 't1';
create index i1 on t1 (id);
alter table t1 replica identity using index i1;
alter table t1 replica identity using index t1_pkey;
select relname, relreplident from pg_class where relname in ('pt','pt1', 'm1') order by 1;
