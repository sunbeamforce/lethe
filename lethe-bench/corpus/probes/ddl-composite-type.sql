-- probe: ddl / composite type
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create type ct as (a int, b text);
select (1,'x')::ct;
