-- probe: ddl / partition by hash
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table p2 (a int) partition by hash (a);
create table p2a partition of p2 for values with (modulus 2, remainder 0);
