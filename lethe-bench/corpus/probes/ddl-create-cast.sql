-- probe: ddl / create cast
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function c2(int) returns text language sql as 'select $1::text';
create cast (int as text) with function c2(int);
