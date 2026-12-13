-- probe: query / tablesample
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table ts1 (a int);
select count(*) from ts1 tablesample bernoulli (50);
