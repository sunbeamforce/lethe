-- probe: ddl / view with check option
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table v0 (a int);
create view v1 as select * from v0 where a > 0 with check option;
