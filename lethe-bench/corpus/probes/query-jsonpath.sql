-- probe: query / jsonpath
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select jsonb_path_query('{"a":[1,2]}'::jsonb, '$.a[*]');
