-- probe: types / interval arithmetic
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select interval '1 month' + date '2020-01-31';
