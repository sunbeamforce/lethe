-- probe: program / trigger
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table tg (a int);
create function tgf() returns trigger language plpgsql as $$ begin return new; end $$;
create trigger tgt before insert on tg for each row execute function tgf();
insert into tg values (1);
