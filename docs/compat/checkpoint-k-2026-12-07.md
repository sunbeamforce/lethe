# Checkpoint K: the rest of PostgreSQL's role semantics (M2k), 2026-12-07

Oracle PostgreSQL 16.16. Plan: the working plan M2k-full-role-semantics (kept by the maintainers, not in this repository) (approved, all stages; passwords stored and checked by parameter, file and program roles accept the grant and refuse the effect). Compat page: `docs/compat/roles-privileges-and-row-security.md`.

## What is new

| Stage | Corpus (statements) | Result |
|---|---|---|
| 1 role options, `CREATE USER` / `GROUP`, `ALTER GROUP`, `RENAME ROLE`, passwords stored as SCRAM-SHA-256 or md5, `pg_authid`, `pg_user`, `pg_shadow`, `pg_group`, real `pg_roles` | `role-ddl` (125) | identical, exact SQLSTATE |
| 2 login: `LOGIN`, `CONNECTION LIMIT`, `CONNECT`, `TEMP`, FATAL startup errors, `-Dlethe.auth=password` | `login-rules` (47; refused logins are statements: `@role! ...`) | identical; the password handshake is covered by engine and server tests because the oracle trusts every login |
| 3 predefined roles, `GRANT SET ON PARAMETER`, superuser-only settings and functions and catalogs, cancel and terminate rights, activity visibility, `COPY` file and program rights, extension rights, `LOCK`, `REINDEX`, `CLUSTER`, `CHECKPOINT`, `CREATE TABLESPACE` | `predefined-roles-and-settings` (171) | identical |
| 4 `aclexplode`, `typacl`, `routines` and the routine, UDT and `role_*` views, search path skipping schemas without `USAGE`, procedures, `ALTER FUNCTION` and function `SET`, `ALTER SCHEMA RENAME`, trigger function checks, comment ownership | `privileges-leftovers` (118) | identical |
| 6 policy recursion (42P17), partitioned tables under their parent's policies, `row_security` hint | `row-level-security-leftovers` (82) | identical |

Corpora so far on the oracle with exact SQLSTATE: twelve, 1,585 statements in the privilege and role ones. Whole project: synthetic cases 108 of 109 (the last needs SERIALIZABLE, M7), oracle against itself 0 of 109, scripts 190, lock matrix 296, shadow run 1,094, public scripts 0 of 8 diverge, metadata calls 0 differ, all with 0 differences. Engine tests `RolesTest` (10) and `PrivilegesTest` (5), server test of role login and the password handshake.

## Migration evidence

The four sweeps (15 original projects, first held-out set, second held-out set, third set): every line at 0 gaps, 0 cascades and 0 lenient.

## Performance

Five interleaved pairs, end of M2j against this build, heavy shared machine load (spread of 2x between runs of the same build). Medians: primary-key lookup 0.103 against 0.096 ms, one connection 22,298 against 21,853 operations per second, sixteen connections 66,651 against 67,255. No difference beyond the noise.

## Bugs found on the way

* A runaway policy recursion (a policy that reads its own table) crashed the connection with a stack overflow; it is now 42P17 as on the server.
* Two bench tests that run corpora could not log in as roles (the harness gained `@role` lines after they were written).
* `pg_stat_activity` showed `idle in transaction` for a session between statements (the implicit transaction did not settle the state).

## Deviations

See the compat page. In short: a user name that is no role connects as the bootstrap superuser; `LOCK TABLE` takes no lock; `REINDEX`, `CLUSTER`, `CHECKPOINT` check and do nothing; table inheritance, large objects, language and foreign-object privileges, `pg_hba.conf` are not provided; collations are not listed in `usage_privileges`; role oids of created roles differ from the server's; `COPY` is covered by engine tests only.
