-- probe: ddl / index gin
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table ix1 (a int[]);
create index ix1g on ix1 using gin (a);
