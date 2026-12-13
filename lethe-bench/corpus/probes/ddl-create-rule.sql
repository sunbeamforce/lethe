-- probe: ddl / create rule
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table r1 (a int);
create table r2 (a int);
create rule rr as on insert to r1 do also insert into r2 values (new.a);
