-- probe: admin / information_schema.columns
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table is1 (a int);
select count(*) from information_schema.columns where table_name = 'is1';
