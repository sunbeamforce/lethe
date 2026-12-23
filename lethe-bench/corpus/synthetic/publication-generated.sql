-- sqlstate: exact
-- publish_generated_columns (18 and later) and generated columns in column lists.
create table t (id int primary key, a int, g int generated always as (a*2) stored);
create publication s1 for table t with (publish_generated_columns = 'stored');
create publication s2 for table t with (publish_generated_columns = 'none');
create publication s3 for table t with (publish_generated_columns = 'bogus');
create publication s4 for table t with (publish_generated_columns);
create publication s5 for table t with (publish_generated_columns = true);
create publication s6 for table t;
create publication s7 for table t (id, g);
create publication s9 for table t (id, g) with (publish_generated_columns = 'none');
create publication s10 for all tables with (publish_generated_columns = 'stored');
select pubname, pubgencols from pg_publication order by length(pubname), 1;
select pubname, attnames from pg_publication_tables where tablename = 't' order by length(pubname), 1;
select p.pubname, prattrs from pg_publication_rel r join pg_publication p on p.oid = r.prpubid order by length(p.pubname), 1;
alter publication s6 set (publish_generated_columns = 'stored');
alter publication s1 set (publish_generated_columns = 'none');
select pubname, pubgencols from pg_publication where pubname in ('s1','s6') order by 1;
