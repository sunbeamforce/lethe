-- probe: query / jsonpath datetime
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select jsonb_path_query('"2023-08-15"'::jsonb, '$.datetime()');
