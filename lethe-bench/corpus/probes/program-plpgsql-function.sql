-- probe: program / plpgsql function
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function pf(int) returns int language plpgsql as $$ begin return $1 + 1; end $$;
select pf(1);
