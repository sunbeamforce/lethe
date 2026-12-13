-- probe: program / prepared statement
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
prepare ps as select 1;
execute ps;
