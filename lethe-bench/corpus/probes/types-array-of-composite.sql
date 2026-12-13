-- probe: types / array of composite
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select array[(1,'a'),(2,'b')]::record[] is not null;
