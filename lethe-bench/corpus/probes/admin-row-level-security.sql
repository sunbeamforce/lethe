-- probe: admin / row level security
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table rls (a int);
alter table rls enable row level security;
create policy pol on rls using (true);
