-- probe: query / cte search/cycle
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
with recursive t(n) as (select 1 union all select n+1 from t where n < 3) search depth first by n set o select * from t;
