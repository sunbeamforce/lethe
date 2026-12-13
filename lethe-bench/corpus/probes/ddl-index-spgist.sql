-- probe: ddl / index spgist
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table ix5 (a int4range);
create index ix5s on ix5 using spgist (a);
