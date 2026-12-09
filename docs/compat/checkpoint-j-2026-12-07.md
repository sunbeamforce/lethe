# Checkpoint J: roles, ownership, privileges and evaluated row level security (M2j), 2026-12-07

Oracle PostgreSQL 16.16. Plan: the working plan M2j-roles-and-privileges (kept by the maintainers, not in this repository) (revision 4, approved). Compat page: `docs/compat/roles-privileges-and-row-security.md`. Oracle facts: `docs/compat/m2j-oracle-facts.md`.

## What is new

| Stage | Corpus (statements) | Result |
|---|---|---|
| 1 ownership, `OWNER TO`, `REASSIGN` / `DROP OWNED`, `DROP ROLE` details, `SECURITY DEFINER` | `ownership` (111) | identical, exact SQLSTATE |
| 2 access lists, `GRANT` / `REVOKE`, memberships, default privileges, `aclitem`, `has_*_privilege`, privilege views | `privileges-model` (251), `privileges-metadata` (68) | identical, exact SQLSTATE |
| 3 privileges enforced for relations, columns, sequences, schemas, functions, views, DDL ownership, role statements | `privileges-enforced` (242, run as real login roles) | identical, exact SQLSTATE |
| 4 row level security evaluated | `row-level-security-evaluated` (153), `row-level-security-tenants` (77) | identical, exact SQLSTATE |

Whole project after the milestone: synthetic cases 103 of 104 (the last needs SERIALIZABLE, M7), oracle against itself 0 of 104, scripts 190, lock matrix 296, shadow run 1,094, public scripts 0 of 8 diverge, metadata calls 0 differ, all with 0 differences. The harness learned to run statements as real login roles (`@role statement`) and to compare whole SQLSTATEs (`-- sqlstate: exact`).

## Migration evidence

Sweeps of the four sets used before (15 original projects, first held-out set, the five open-source projects of the second set, the third set): every line at 0 gaps, 0 cascades and 0 lenient, with privileges enforced and policies evaluated. No fourth held-out set was fetched in this milestone (deferred; the plan asked for one).

## Bugs found on the way

* **Compiled function statements were shared between sessions** (found by the multi-tenant corpus): a function read another session's settings, so an owner saw the tenant another role had set. They are now kept per session. This is an older bug, not caused by M2j.
* `DROP TABLE` on a view or a sequence said "does not exist"; the server says `"x" is not a table` (42809).
* `aclitem` text, role names in `aclitem`, and the role oid scheme (the earlier `20000 + index` changed when roles were added) were reworked.

## Performance

Five interleaved pairs, end of M2i against this build, under heavy shared machine load. Medians: primary-key lookup 0.101 against 0.104 ms, one connection 23,776 against 24,025 operations per second, sixteen connections 83,419 against 83,442. No difference beyond the noise (one baseline run of 14,002 ops/s on one connection was an outlier).

## Deviations

See the compat page. In short: not a security boundary (no side channels, no `leakproof`); `aclexplode`, `information_schema.routines` and `routine_privileges`, `typacl` are missing; a schema on the search path without `USAGE` is an error only when named; policy and user conditions may be evaluated in a different order; `COPY` is covered by engine tests only because the harness cannot compare it. The rest of PostgreSQL's role semantics (role options such as `PASSWORD` and `VALID UNTIL`, predefined roles, setting rights, login limits, the leftovers above) is planned in the working plan M2k-full-role-semantics (kept by the maintainers, not in this repository), awaiting approval.
