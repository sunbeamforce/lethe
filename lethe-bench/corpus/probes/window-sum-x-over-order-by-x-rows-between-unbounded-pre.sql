-- probe: window / sum(x) over (order by x rows between unbounded preceding and current row exclude current row)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select sum(x) over (order by x rows between unbounded preceding and current row exclude current row) from (values (1),(2),(3)) v(x) order by x;
