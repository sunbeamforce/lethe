-- probe: tx / lock table
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
begin;
create table lk (a int);
lock table lk in access exclusive mode;
commit;
