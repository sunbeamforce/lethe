# Checkpoint E: network types, citext and range types (M2e), measured 2026-12-05

Same machine as earlier checkpoints, loaded by other work; oracle PostgreSQL 16.16.

| Item | Corpus (statements) | Result |
|---|---|---|
| 0a `inet`, `cidr`, `macaddr`, `macaddr8` | `network-types` (69) + pgjdbc scenario | identical |
| 0b `citext` extension | `citext` (51) | identical |
| 1 Range types (six built-in) | `ranges` (67) + pgjdbc scenario | identical |
| 2 Range operators | `range-operators` (41) | identical |
| 3 Exclusion constraints, gist indexes accepted | `exclusion-constraints` (80), 5 multi-session scripts, 10,000-row insert test | identical |

308 new corpus statements. Whole project: synthetic cases 70 of 71 (the last needs `SERIALIZABLE`), scripts 184 (0 differ), lock matrix 296, shadow run 1,094, all 0 differ; migration evidence both-accept 7,305 of 8,433 (86.6%), real gaps 17; performance unchanged (key lookup 0.094 to 0.100 ms, one connection 24 thousand statements per second).

Deviations: arrays of `inet`/ranges are read by pgjdbc `getObject` as strings (text and `getString` agree); `citext` OID is fixed and folding is ASCII; exclusion buckets use `=` elements only; multiranges and custom ranges (`CREATE TYPE ... AS RANGE`) are not done (optional items 5 and 6 of the plan, need a go-ahead).
