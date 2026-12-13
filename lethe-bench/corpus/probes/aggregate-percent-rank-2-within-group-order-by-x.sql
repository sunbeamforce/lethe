-- probe: aggregate / percent_rank(2) within group (order by x)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select percent_rank(2) within group (order by x) from (values (1),(2),(3)) v(x);
