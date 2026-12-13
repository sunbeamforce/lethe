-- probe: ddl / create sequence options
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create sequence sq1 start 5 increment 2 cycle;
select nextval('sq1');
