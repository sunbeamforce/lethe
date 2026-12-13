-- probe: ddl / exclusion constraint (gist)
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create extension if not exists btree_gist;
create table e1 (r int4range, exclude using gist (r with &&));
