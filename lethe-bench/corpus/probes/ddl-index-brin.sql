-- probe: ddl / index brin
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table ix3 (a int);
create index ix3b on ix3 using brin (a);
