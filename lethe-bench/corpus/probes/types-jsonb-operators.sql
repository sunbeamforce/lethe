-- probe: types / jsonb operators
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select '{"a":{"b":1}}'::jsonb #> '{a,b}', '{"a":1}'::jsonb ? 'a', '{"a":1}'::jsonb @> '{"a":1}';
