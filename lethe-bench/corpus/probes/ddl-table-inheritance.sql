-- probe: ddl / table inheritance
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table h1 (a int);
create table h2 () inherits (h1);
