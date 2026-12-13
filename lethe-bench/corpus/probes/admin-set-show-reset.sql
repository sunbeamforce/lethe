-- probe: admin / set/show/reset
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
set work_mem = '8MB';
show work_mem;
reset work_mem;
