-- probe: window / nth_value(x, 2) over (order by x)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select nth_value(x, 2) over (order by x) from (values (1),(2),(3)) v(x) order by x;
