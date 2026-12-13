-- probe: ddl / generated stored column
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table g1 (a int, b int generated always as (a*2) stored);
insert into g1 (a) values (2);
select b from g1;
