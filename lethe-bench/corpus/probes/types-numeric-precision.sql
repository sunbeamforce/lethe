-- probe: types / numeric precision
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select (1.0/3)::numeric(20,15);
