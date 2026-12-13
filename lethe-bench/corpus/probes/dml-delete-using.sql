-- probe: dml / delete using
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table d5 (id int);
insert into d5 values (1);
delete from d5 using (values (1)) s(i) where d5.id = s.i;
