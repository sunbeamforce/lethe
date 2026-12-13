-- probe: program / plpgsql loop + cursor
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function pc() returns int language plpgsql as $$ declare s int := 0; r record; begin for r in select * from generate_series(1,3) g loop s := s + r.g; end loop; return s; end $$;
select pc();
