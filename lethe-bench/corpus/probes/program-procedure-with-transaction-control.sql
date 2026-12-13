-- probe: program / procedure with transaction control
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create procedure pt() language plpgsql as $$ begin commit; end $$;
call pt();
