-- sqlstate: exact
-- has_foreign_data_wrapper_privilege, has_server_privilege and rollback of foreign-data DDL.
drop foreign data wrapper if exists ha cascade;
drop role if exists hu;
create role hu;
create foreign data wrapper ha;
create server hb foreign data wrapper ha;
select has_foreign_data_wrapper_privilege('ha', 'usage'), has_server_privilege('hb', 'usage');
select has_foreign_data_wrapper_privilege('hu', 'ha', 'usage'), has_server_privilege('hu', 'hb', 'usage');
grant usage on foreign server hb to hu;
select has_server_privilege('hu', 'hb', 'usage'), has_server_privilege('hu', 'hb', 'usage with grant option');
select has_server_privilege('hu', 'nosuch', 'usage');
select has_server_privilege('hu', (select oid from pg_foreign_server where srvname = 'hb'), 'usage');
begin;
create foreign data wrapper hrb;
create server hrs foreign data wrapper hrb;
create user mapping for hu server hrs;
select count(*) from pg_foreign_server where srvname = 'hrs';
rollback;
select count(*) from pg_foreign_server where srvname = 'hrs';
select count(*) from pg_foreign_data_wrapper where fdwname = 'hrb';
drop foreign data wrapper ha cascade;
drop role hu;
