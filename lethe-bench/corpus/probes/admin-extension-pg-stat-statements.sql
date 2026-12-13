-- probe: admin / extension pg_stat_statements
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create extension if not exists pg_stat_statements;
