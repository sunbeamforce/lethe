-- probe: program / sql function
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function sf(int) returns int language sql as 'select $1 + 1';
select sf(1);
