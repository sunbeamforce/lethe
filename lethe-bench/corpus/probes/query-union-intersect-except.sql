-- probe: query / union/intersect/except
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select 1 union select 2 intersect select 2 except select 3;
