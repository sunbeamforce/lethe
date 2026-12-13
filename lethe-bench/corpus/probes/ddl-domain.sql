-- probe: ddl / domain
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create domain dm as int check (value > 0);
select 1::dm;
