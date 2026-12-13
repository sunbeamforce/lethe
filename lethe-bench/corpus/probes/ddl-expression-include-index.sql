-- probe: ddl / expression + include index
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table ix6 (a int, b int);
create index ix6i on ix6 (lower(a::text)) include (b);
