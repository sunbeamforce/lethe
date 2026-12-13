-- probe: ddl / create statistics
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table st (a int, b int);
create statistics sts on a, b from st;
