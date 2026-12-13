-- probe: query / fetch first with ties
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select x from (values (1),(2),(3)) v(x) order by x fetch first 1 rows with ties;
