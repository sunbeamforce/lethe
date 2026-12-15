-- sqlstate: exact
drop table if exists gb_t;
drop role if exists gb_g; drop role if exists gb_r; drop role if exists gb_o;
create role gb_o; create role gb_g; create role gb_r;
create table gb_t (a int);
alter table gb_t owner to gb_o;
grant select on gb_t to gb_g with grant option;
grant insert on gb_t to gb_g;
grant select, insert on gb_t to gb_r granted by gb_g;
select has_table_privilege('gb_r', 'gb_t', 'select') as sel, has_table_privilege('gb_r', 'gb_t', 'insert') as ins;
select relacl::text from pg_class where relname = 'gb_t';
drop table gb_t; drop role gb_g; drop role gb_r; drop role gb_o;
