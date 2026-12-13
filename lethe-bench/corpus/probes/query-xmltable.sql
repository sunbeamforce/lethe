-- probe: query / xmltable
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select * from xmltable('/r/i' passing '<r><i>1</i></r>'::xml columns v int path '.');
