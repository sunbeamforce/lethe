-- probe: ddl / create operator
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function myeq(int,int) returns boolean language sql as 'select $1 = $2';
create operator === (leftarg = int, rightarg = int, function = myeq);
