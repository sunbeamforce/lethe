-- probe: dml / copy from stdin absent: copy to program refusal ok
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table d7 (id int);
insert into d7 values (1);
select count(*) from d7;
