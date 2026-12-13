-- probe: dml / insert on conflict
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table d1 (id int primary key, v int);
insert into d1 values (1,1) on conflict (id) do update set v = excluded.v;
select * from d1;
