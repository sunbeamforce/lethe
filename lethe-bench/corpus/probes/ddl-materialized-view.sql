-- probe: ddl / materialized view
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table m0 (a int);
create materialized view m1 as select * from m0;
refresh materialized view m1;
