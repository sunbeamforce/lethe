-- sqlstate: exact
-- Dropped columns under inheritance, partitions, foreign keys, triggers and statistics.
drop table if exists dp, dc, pt, pt1, fk1, fk2, tr cascade;
drop function if exists tf();
create table dp (id int, a int, b text, c int);
create table dc (x int) inherits (dp);
alter table dp drop column a;
select c.relname, attnum, attname, attisdropped, attinhcount, attislocal from pg_attribute a join pg_class c on c.oid = a.attrelid where c.relname in ('dp','dc') and attnum > 0 order by 1, 2;
select relname, relnatts from pg_class where relname in ('dp','dc') order by 1;
alter table dp add column a int;
select c.relname, attnum, attname, attisdropped from pg_attribute a join pg_class c on c.oid = a.attrelid where c.relname in ('dp','dc') and attnum > 0 order by 1, 2;
create table pt (id int, x int, v int) partition by range (id);
alter table pt drop column x;
create table pt1 partition of pt for values from (0) to (10);
select c.relname, attnum, attname, attisdropped from pg_attribute a join pg_class c on c.oid = a.attrelid where c.relname in ('pt','pt1') and attnum > 0 order by 1, 2;
create table fk1 (id int primary key, junk int, v int);
alter table fk1 drop column junk;
create table fk2 (id int, junk int, r int references fk1 (id));
alter table fk2 drop column junk;
select conname, conkey, confkey from pg_constraint where conrelid = 'fk2'::regclass and contype = 'f';
select ordinal_position, column_name from information_schema.columns where table_name = 'fk2' order by 1;
create table tr (a int, b int, c int);
alter table tr drop column a;
create function tf() returns trigger language plpgsql as 'begin return new; end';
create trigger tt before update of c on tr for each row execute function tf();
select tgattr from pg_trigger where tgrelid = 'tr'::regclass;
create statistics tst on b, c from tr;
select stxkeys from pg_statistic_ext where stxname = 'tst';
