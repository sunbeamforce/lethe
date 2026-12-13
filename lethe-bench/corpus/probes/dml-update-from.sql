-- probe: dml / update from
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table d4 (id int, v int);
insert into d4 values (1,1);
update d4 set v = s.x from (values (1,9)) s(i,x) where d4.id = s.i;
select * from d4;
