-- sqlstate: exact
-- pg_inherits, relhassubclass, attislocal, attinhcount, conislocal and coninhcount.
drop table if exists g cascade;
drop table if exists c2 cascade;
drop table if exists c1 cascade;
drop table if exists q cascade;
drop table if exists p cascade;
create table p (a int not null default 5, b text, constraint p_chk check (a > 0));
create table q (a int, z text);
create table c1 (x int) inherits (p);
create table c2 (b text not null) inherits (p, q);
create table g (y int) inherits (c1);
insert into g values (1,'b',2,3);
select inhrelid::regclass, inhparent::regclass, inhseqno from pg_inherits order by inhrelid::regclass::text, inhparent::regclass::text;
select relname, relhassubclass from pg_class where relname in ('p','q','c1','c2','g') order by 1;
select attrelid::regclass, attname, attislocal, attinhcount, attnotnull from pg_attribute where attrelid in ('c1'::regclass,'c2'::regclass,'g'::regclass) and attnum>0 order by 1,2;
select conrelid::regclass::text, conname, conislocal, coninhcount from pg_constraint where conrelid in ('p'::regclass,'c1'::regclass,'c2'::regclass,'g'::regclass) order by 1,2;
select tableoid::regclass, * from p order by 1, 2;
select pg_get_constraintdef(oid), conname from pg_constraint where conname = 'p_chk' order by conrelid::regclass::text;
