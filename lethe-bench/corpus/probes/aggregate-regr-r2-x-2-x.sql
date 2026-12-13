-- probe: aggregate / regr_r2(x*2, x)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select regr_r2(x*2, x) from (values (1),(2),(3)) v(x);
