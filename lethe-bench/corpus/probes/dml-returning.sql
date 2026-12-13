-- probe: dml / returning
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table d6 (id serial, v int);
insert into d6 (v) values (1) returning id, v;
