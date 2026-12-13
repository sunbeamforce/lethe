-- probe: dml / merge returning (PG17)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table d3 (id int primary key, v int);
merge into d3 t using (values (1,1)) s(id,v) on t.id = s.id when not matched then insert values (s.id, s.v) returning t.id;
