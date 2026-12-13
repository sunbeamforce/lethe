-- probe: program / cursor
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
begin;
declare cu cursor for select 1;
fetch 1 from cu;
commit;
