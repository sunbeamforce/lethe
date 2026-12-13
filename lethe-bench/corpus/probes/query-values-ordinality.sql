-- probe: query / values/ordinality
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select * from unnest(array[10,20]) with ordinality as t(v, o);
