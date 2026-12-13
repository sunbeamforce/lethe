-- probe: query / generate_series timestamp
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select count(*) from generate_series('2020-01-01'::timestamp, '2020-01-03', interval '1 day');
