# 0017. A cost model for plan shapes, fitted to the oracle

- Status: accepted
- Date: 2026-12-07
- Decides: that Lethe chooses scan and join methods with a cost model and table statistics, and how the model is obtained (M7 stage 4)

## Context
Earlier milestones execute queries with fixed rules (index probes when a key is pinned, hash joins, ...) and have no planner statistics (`ANALYZE` does nothing). M7 needs `EXPLAIN` that shows the server's plan shapes and `SERIALIZABLE` whose predicate locks depend on the access path the server picks (a sequential scan locks the relation, an index scan locks pages and tuples). The server chooses by cost and statistics. The documentation names the cost parameters but not the formulas, and the project rule is that behaviour comes from documentation and differential tests, never from the server's source.

## Decision
Lethe gets a small planner: `ANALYZE` fills `relpages`, `reltuples` and `pg_statistic` as the server does for tables below its 30,000-row sample, and a cost model chooses scans, joins and aggregation honouring the `enable_*` and cost settings. **The formulas are fitted to the oracle**: generated tables and `EXPLAIN` costs and row estimates are compared with the model until they agree, formula by formula. The measure is the agreement rate of the chosen plan shape on a generated corpus (target at least 98%), published with the disagreements.

## Consequences
Plans with nearly equal costs can differ from the server's; the compat page prints the rate. The executor uses the chosen scan and join method where it can. Parallel plans are out of scope.
