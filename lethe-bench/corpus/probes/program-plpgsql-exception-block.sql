-- probe: program / plpgsql exception block
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function pe() returns int language plpgsql as $$ begin return 1/0; exception when division_by_zero then return -1; end $$;
select pe();
