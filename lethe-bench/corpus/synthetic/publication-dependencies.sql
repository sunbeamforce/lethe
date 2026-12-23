-- sqlstate: exact
-- Dropping, renaming and retyping columns used by row filters and column lists.
drop publication if exists c1,c2,c3,c4,c5,c6,c7,c8,c9,d1,d2,e1,f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13,f14,f15,f16,f17,f18,f19,f20,g1,g2,g3,h1,h2,h3,h4;
create table t (id int primary key, a int, b int, c text);
create table u (id int primary key, a int);
create table w (id int primary key, a int);
create publication h1 for table t (id, a);
create publication h2 for table t where (a > 1 and b > 1);
create publication h3 for table u (id, a), w where (a > 1);
create publication h4 for table t;
alter table t drop column a;
alter table t drop column b;
alter table t drop column c;
alter table t drop column a cascade;
select p.pubname, c.relname, prattrs, pg_get_expr(prqual, prrelid) from pg_publication_rel r join pg_publication p on p.oid = r.prpubid join pg_class c on c.oid = r.prrelid order by 1, 2;
select pubname, tablename, attnames, rowfilter from pg_publication_tables order by 1, 2;
alter table u rename column a to aa;
alter table w rename column a to aa;
select p.pubname, c.relname, prattrs, pg_get_expr(prqual, prrelid) from pg_publication_rel r join pg_publication p on p.oid = r.prpubid join pg_class c on c.oid = r.prrelid order by 1, 2;
alter table w alter column aa type bigint;
alter table u alter column aa type bigint;
alter table t drop column b cascade;
select p.pubname, c.relname, prattrs, pg_get_expr(prqual, prrelid) from pg_publication_rel r join pg_publication p on p.oid = r.prpubid join pg_class c on c.oid = r.prrelid order by 1, 2;
drop table u;
select pubname, tablename from pg_publication_tables order by 1, 2;
select pg_get_expr(prqual, prrelid) from pg_publication_rel limit 1;
