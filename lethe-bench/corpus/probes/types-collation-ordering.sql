-- probe: types / collation ordering
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select x from (values ('b'),('A'),('a')) v(x) order by x collate "C";
