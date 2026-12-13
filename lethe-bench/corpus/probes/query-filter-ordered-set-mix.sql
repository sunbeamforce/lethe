-- probe: query / filter/ordered-set mix
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select string_agg(x::text, ',') filter (where x>1) from (values (1),(2),(3)) v(x);
