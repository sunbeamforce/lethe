-- probe: types / timestamptz at time zone
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select timestamptz '2020-01-01 00:00+00' at time zone 'Asia/Dhaka';
