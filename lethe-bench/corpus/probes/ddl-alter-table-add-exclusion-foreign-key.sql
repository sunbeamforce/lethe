-- probe: ddl / alter table add exclusion/foreign key
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table fk1 (id int primary key);
create table fk2 (id int references fk1 on delete cascade);
