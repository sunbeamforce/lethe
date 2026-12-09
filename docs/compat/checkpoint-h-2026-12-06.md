# Checkpoint H: temporary tables, constraint triggers, information_schema and the bugs they exposed (M2h), 2026-12-06

Oracle PostgreSQL 16.16. Plan: the working plan M2h-temp-tables-and-triggers (kept by the maintainers, not in this repository) (revision 5, approved).

## What is new

| Stage | Corpus (statements) / script | Result |
|---|---|---|
| 1 `SELECT ... INTO`, unlogged tables, `SET LOGGED/UNLOGGED` | `select-into` (88) | identical |
| 2 temporary tables, views and sequences, `LIKE`, `ON COMMIT`, three search paths | `temp-tables` (164), 6 multi-session scripts | identical |
| 3 temp tables in pgjdbc metadata | 7 more `DatabaseMetaData` calls (19 in all) | identical |
| 4 constraint triggers, `pg_trigger` | `constraint-triggers` (138) | identical |
| 5 information_schema views | `information-schema-views` (31) | identical |
| 6, found by the evidence | `key-name-collisions` (73), `sequence-defaults` (36), `constraint-names` (44) | identical |

574 new corpus statements. Whole project: synthetic cases 93 of 94 (the last needs `SERIALIZABLE`, M7), scripts 190 (0 differ; two deadlock scripts flaked once under heavy machine load and passed on their own), lock matrix 296, shadow run 1,094, public scripts 0 of 8 diverge, metadata calls 0 differ, 5 engine tests for temp tables.

## Migration evidence

| Set | Statements | Both accept | Lethe gaps (+ cascades) | Lethe more lenient |
|---|---|---|---|---|
| 15 original projects (used to choose fixes since M2d) | 8,429 | 7,373 | **0 (+ 0)** | **0** |
| first held-out set, 7 projects (**a training set since M2g round 2**) | 2,177 | 1,256 (checkpoint G: 1,222) | **0 (+ 0)** (G: 17 + 17) | **0** |
| **second held-out set, 5 projects, never seen before** (see "Licences": two of the 7 first chosen are left out) | 4,150 | **4,055 (97.7%)** | 61 (+ 18) | 0 |

The second set was chosen by the rule written into the plan before anything was fetched; two amendments were needed (repository search finds migration tools, not applications, so the pool came from code search for `V10__`, `V15__` and `V20__` files) and both were committed before any file was read. Project names are not in the repo. The rule produced 7 projects; after a licence check (below) two of them are left out, so the set reported here has 5, and 2 of those 5 have no gap at all. The 61 gaps and 18 cascades come entirely from the 3 projects that have any, and leaving the two out removes no gap: the first run, with all 7, was 5,040 statements, 4,741 accepted by both (94.1%), the same 61 gaps and 18 cascades, 0 lenient.

**What is left in the second set, ranked:**

| Cause | Statements | Notes |
|---|---|---|
| Row level security: `CREATE POLICY`, `ALTER TABLE ... ENABLE | FORCE ROW LEVEL SECURITY` | 57 | one project; refused loudly (enforcing nothing would be silently wrong) |
| `ALTER TABLE ... RENAME COLUMN` on a table with CHECK constraints | 2 | refused loudly; the CHECK expressions have to be rewritten |
| type `regcollation` (a `DO` block) | 1 | |
| `42P01 missing FROM-clause entry` (a CTE query) | 1 | not yet isolated |
| cascades (`42703 column does not exist` and the like) | 18 | follow the refused statements above |

These are the candidates for the next round; the first two are the ones with real demand (row level security is common in multi-tenant schemas).

## Licences of the projects the evidence uses

Every sweep reads a project's migration scripts and runs them locally on PostgreSQL and on Lethe; nothing of a project is copied into this repository, and the corpora are written by hand (the only third-party files in the repo are the four Apache-2.0 schema sets under `lethe-bench/corpus/`, kept unmodified, with their licence in its `MANIFEST.md`). Declared licences of the 29 projects used in the three sets: Apache-2.0, MIT or BSD-3-Clause for 22; EPL-2.0 for 1 and AGPL-3.0 for 3 (copyleft that applies to distributing or changing that software, not to running its scripts to measure compatibility, which is all that was done); and three that are **not open source**: ThingsBoard (Business Source License 1.1; non-production use is allowed, which is what the sweep is; it stays in the first set), picsou-finance (Apache-2.0 with a Commons Clause: no selling or building a commercial product on it) and Wukong AICRM (a non-commercial use agreement: commercial or production use needs written authorisation). The last two were picked mechanically by the selection rule, which looked at stars and script counts, not at the licence. They produced no gap and no fix, and they are **taken out of the second set's numbers above**; the data of both is to be deleted from the scratchpad and the rule gets one more condition for later rounds: only OSI-approved licences.

## The long-standing 42P07 / 42P16 pair, explained

Checkpoint G left two unexplained failures in one project. Bisecting with a small probe found three separate Lethe bugs behind them, all fixed here: (1) a constant sequence name in a column default (`DEFAULT nextval('s')`) was looked up only when a row was inserted, the server looks it up when the table is created, so a missing sequence let Lethe create a table the server refuses; (2) index and key names were not unique within a schema (a second `ADD CONSTRAINT pk_x PRIMARY KEY` of the same name on another table was accepted), and names made up for unnamed keys were not numbered (`t_pkey`, `t_pkey1`); (3) constraint names were not unique per table (`ADD CONSTRAINT c FOREIGN KEY` twice), nor numbered when made up (`t_a_fkey1`).

## Other bugs found by the evidence and by two reviews

`SELECT ... INTO table` returned the rows and created no table (silent); `OLD` in an INSERT row trigger had no type; `current_schemas()` and `current_schema()` ignored `search_path`; `CREATE TABLE ... (LIKE ...)` did not exist; unlogged tables reported `relpersistence p`; `ADD CONSTRAINT ... USING INDEX` ignored the index; `DROP SEQUENCE` ignored columns that use it, and `... CASCADE` was refused; `pg_trigger` did not exist; the oid map kept dropped tables and their rows alive for ever (now weak).

## Performance

An interleaved A/B on the same machine under the same heavy load (3 runs each, end of M2g against this build): primary-key lookup median 0.100, 0.101, 0.105 ms against 0.101, 0.102, 0.104 ms; one connection 24,452, 22,120, 22,441 operations per second against 16,825, 23,856, 24,423; sixteen connections 85,474, 82,017, 80,372 against 82,626, 81,479, 83,441. No measurable difference. The absolute numbers are lower than in checkpoints F and G because other processes were using the machine (load average 12 to 30); the exit criterion (within 10% with no temp objects) holds as measured in pairs.

## Deviations

Temporary functions and types, SQL-level `PREPARE`/`EXECUTE`; reading another session's *empty* temp table (the server allows it, Lethe refuses all access with 0A000); a `DROP` in an open transaction is visible to other sessions at once (as for all DDL here); DML on an existing temp table inside a `READ ONLY` transaction was refused (fixed in M2i; creating a temp table there is refused by the server too); `DISCARD TEMP` inside a transaction block cannot be rolled back; identical `UNIQUE` constraints in one `CREATE TABLE` are all kept (the server merges them); information_schema is still missing `view_column_usage` (needs per-column dependency tracking, a guess would be wrong), `routines`, `parameters`, privilege, collation, foreign-data and `sql_*` views, and the oracle's `NOT NULL` pseudo check constraints; `pg_trigger` lists user triggers only; `MATCH FULL` foreign keys are refused; the `pg_temp_N` number is Lethe's session id, not the server's backend slot.
