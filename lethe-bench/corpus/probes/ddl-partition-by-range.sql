-- probe: ddl / partition by range
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table p1 (a int) partition by range (a);
create table p1a partition of p1 for values from (0) to (10);
insert into p1 values (5);
select count(*) from p1a;
