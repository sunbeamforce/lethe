-- probe: ddl / identity column
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table i1 (id int generated always as identity, v int);
insert into i1 (v) values (1);
select id from i1;
