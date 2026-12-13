-- probe: ddl / deferrable constraint
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table df (id int primary key, r int, constraint f foreign key (r) references df (id) deferrable initially deferred);
