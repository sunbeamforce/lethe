-- probe: admin / copy to stdout
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table cp (a int);
insert into cp values (1);
copy cp to stdout;
