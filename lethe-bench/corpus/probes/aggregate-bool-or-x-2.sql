-- probe: aggregate / bool_or(x>2)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select bool_or(x>2) from (values (1),(2),(3)) v(x);
