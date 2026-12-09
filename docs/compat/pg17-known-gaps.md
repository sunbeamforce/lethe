# PostgreSQL 17: what Lethe does not model yet (profile `lethe.postgres.version=17`)

Lethe 0.1.0 targets PostgreSQL 16 and 17. Behaviour that differs in 17 is a version rule; behaviour that is new in 17 and not built is refused where it can be detected. The list below is checked by the differential suite against a real 17.12 (`pg17-known-gaps.txt` in `lethe-conformance`).

| 17 feature | What Lethe does | Notes |
|---|---|---|
| `MERGE ... RETURNING` | refuses: 0A000 "MERGE ... RETURNING is not supported yet" | |
| `MERGE ... WHEN NOT MATCHED BY SOURCE` | refuses: 0A000 | |
| `MERGE` into an updatable view | refuses: 0A000 "cannot execute MERGE on relation" | the server accepts it in 17 |
| infinite intervals (`'infinity'::interval`) | rejects the input as invalid (22007) instead of accepting it | not a named refusal yet |
| `to_timestamp` with `TZ` | accepts offsets and `UTC`/`GMT`/`Z`/`UT`; other zone names refuse with 0A000 | |
| `EXPLAIN` with an `IN` list, and `IS NULL` tests in joins | refused (0A000): 17 costs array conditions differently and folds some null tests | 16 prints these exactly; the rules were not re-verified for 17 |

Version rules that are implemented (and covered by the 17 run): the `MAINTAIN` table privilege and the `pg_maintain` role, `server_version` and `version()`, the `MERGE` parse tree, `check_constraints` deparse without the outer parentheses, `{{}}` as an empty array literal, the oids of the built-in text search dictionaries, and `min`/`max` plans (no `IS NOT NULL` condition on a NOT NULL column, `InitPlan 1` without the parameter note).
