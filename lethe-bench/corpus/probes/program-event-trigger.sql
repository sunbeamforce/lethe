-- probe: program / event trigger
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function etf() returns event_trigger language plpgsql as $$ begin null; end $$;
create event trigger et on ddl_command_end execute function etf();
