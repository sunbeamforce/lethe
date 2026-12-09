# M2j stage 0: what PostgreSQL 16.16 does (probes 400, 401, 410, 411, 2026-12-07)

Sessions logged in as real roles (`connectAs`), because from a superuser session `SET ROLE` always succeeds. Role and object names below are the probes' own.

## Login and role switching
* A role with `LOGIN` connects with no password on the embedded oracle (trust). `current_user = session_user = the role`.
* `SET ROLE r` by a plain role needs membership with the SET option: otherwise 42501 `permission denied to set role "r"` (also for `postgres`); `SET SESSION AUTHORIZATION x` by a plain role: 42501 `permission denied to set session authorization "x"`. A member (`grant g to u`) may `SET ROLE g`: `current_user = g`, `session_user = u`. `GRANT g TO u WITH INHERIT FALSE, SET TRUE` is accepted.
* `alter table t owner to r` needs the right to `SET ROLE r`: 42501 `must be able to SET ROLE "r"`; a non-owner gets `must be owner of table t`.
* `pg_auth_members` (16) has `admin_option`, `inherit_option`, `set_option`; the built-in `pg_monitor` memberships are in it too. `ALTER ROLE ... NOINHERIT` after a grant leaves that grant's `inherit_option = t` and the group's rights still reach the member.
* A plain role dropping a role: 42501 `permission denied to drop role`; `DROP ROLE` with an owned object or a privilege: 2BP01 `role "r" cannot be dropped because some objects depend on it`; `REASSIGN OWNED BY old TO new` moves ownership; `DROP OWNED BY` by a plain role for a role it is not: 42501 `permission denied to drop objects`.
* Oracle quirk to avoid in corpora: `DROP OWNED BY` several roles after `ALTER DEFAULT PRIVILEGES FOR ROLE ...` ended in XX000 `could not find tuple for default ACL`; corpora revoke default privileges explicitly before dropping roles.

## Ownership
* The creator owns: `pg_tables.tableowner`, `pg_proc.proowner`, `pg_namespace.nspowner`. A non-owner's `ALTER TABLE`, `DROP TABLE`, `CREATE INDEX`, `COMMENT` are 42501 `must be owner of table t` (even before checking privileges); `TRUNCATE` without the privilege is `permission denied for table t`.
* A fresh database: a plain role cannot `CREATE` in `public` (`permission denied for schema public`) and cannot `CREATE SCHEMA` (`permission denied for database <name>`, which embeds the database name: corpora compare the SQLSTATE and the message with the name normalised, since the oracle and Lethe name their databases differently).

## Privileges
* `relacl` text: `{s0a=arwdDxt/s0a,s0b=r*/s0a,s0g=r/s0b}`; `*` is the grant option; the owner's entry appears once any grant is made (NULL before).
* `GRANT ... WITH GRANT OPTION` lets the grantee grant on; `REVOKE` of a privilege others were given through it: 2BP01 `dependent privileges exist` (hint: use CASCADE); `REVOKE ... CASCADE` removes the dependents. `GRANT ALL` gives `arwdDxt`.
* Column privileges: `GRANT UPDATE (v)` shows in `pg_attribute.attacl` as `{s0b=w/s0a}`; `update ... set v` works, other columns need the table privilege. Also a member's privileges reach through group grants (`inherit`).
* Sequences: `nextval` needs `USAGE`/`UPDATE`: `permission denied for sequence s0seq`; `setval` needs `UPDATE`; `currval` works after the role's own `nextval`.
* Functions: `EXECUTE` goes to `PUBLIC` by default (`proacl` is NULL then); after `REVOKE ... FROM PUBLIC` the owner shows as `{s0a=X/s0a,s0b=X/s0a}`; refusal is `permission denied for function s0f`.
* `SECURITY DEFINER`: `current_user` inside is the function's owner, outside the caller; `prosecdef = t`.
* Views: a plain role needs privilege on the view (`permission denied for view v`), and the view reads its base table with the **owner's** rights; with `security_invoker = on` it uses the caller's rights (and policies).
* Foreign keys: `INSERT` into a referencing table works for a role with no privilege on the referenced table (the check is internal); `CREATE TABLE ... REFERENCES` needs `REFERENCES` on the target.
* `information_schema.tables` lists, for a plain role, only the tables it owns or holds a privilege on (also through a group); the owner and superusers see all.
* `aclexplode(relacl)` returns `(grantor oid, grantee oid, privilege_type, is_grantable)`; `acldefault('r', owner)` is `{owner=arwdDxt/owner}`; `makeaclitem(grantee, grantor, 'SELECT,INSERT', true)` is `s0b=a*r*/s0a` (letters sorted as the server prints them); **there is no `aclitem @> aclitem` operator** (the plan's earlier claim was wrong); containment is `aclcontains(aclitem[], aclitem)`, to be probed in stage 2.
* `has_any_column_privilege`, `has_column_privilege`, `has_database_privilege`, `has_type_privilege`, `has_language_privilege`, `pg_has_role(..., 'member'|'usage'|'set')` answer for any role named.
* `ALTER DEFAULT PRIVILEGES FOR ROLE r IN SCHEMA s GRANT SELECT ON TABLES TO t`: later tables created by `r` get `{r=arwdDxt/r,t=r/r}`; `pg_default_acl` row `(defaclrole, defaclobjtype 'r', defaclacl)`.

## Row level security evaluation (plain roles, owner `o`, table with RLS enabled)
* No policy: a plain role reads nothing and writes nothing (no error); the owner and a `BYPASSRLS` role see everything; `FORCE` makes the owner subject to policies (an owner's insert violating a `WITH CHECK`: 42501 `new row violates row-level security policy for table "t"`).
* A `SELECT` policy only: `UPDATE`/`DELETE` by that role affect 0 rows, silently. `FOR ALL` policy with `USING` and `WITH CHECK`: insert, update of rows into other tenants are 42501 as above; update of rows it cannot see affects 0 rows; `INSERT ... RETURNING` works if the new row passes the `SELECT` policy.
* `ON CONFLICT DO UPDATE` on a row the role may not see or whose new values fail the check: 42501 `new row violates row-level security policy`; `DO NOTHING` on such a conflict returns 0 rows without an error.
* Permissive policies are OR-ed, a restrictive one AND-ed on top; a role with no applicable permissive policy gets nothing.
* Policy expressions use `current_user` as the invoking role; a policy with a subquery on another table needs the invoking role to have the privilege on it (`permission denied for table s1sub`); that error comes at plan time, so `explain` and `copy` fail the same way.
* Foreign key checks ignore policies (`insert into fk values (10)` works though the role cannot see row 10).
* A view reads its table as the **view owner** (policies of the owner apply, or none for an owner without `FORCE`); a `security_invoker` view applies the caller's policies.
* `set row_security = off` makes a query that would be filtered fail: 42501 `query would be affected by row-level security policy for table "t"`; no effect for roles that are exempt.
* `DELETE ... RETURNING` order follows the physical row order (`1, 5, 7, 2` after updates), as for every other statement; Lethe's heap order already follows the server.
* The pgjdbc statement API refuses `COPY` (0A000), so `COPY` is tested through `CopyManager`, not the harness.

## Harness
* `BenchDatabase.connectAs(role)` and per-line `@role statement` in `OracleProbeTest` (a login the engine refuses prints `LOGIN REFUSED`). Lethe's candidate already connects as `postgres`.
