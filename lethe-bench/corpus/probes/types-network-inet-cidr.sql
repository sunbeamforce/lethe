-- probe: types / network inet/cidr
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select '192.168.1.0/24'::cidr >> '192.168.1.5'::inet;
