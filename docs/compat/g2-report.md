# Gate G2 report (in progress, started 2026-12-08)

Gate G2: at least 95% of the selected suites' tests pass on Lethe, every failure listed with a reason, and zero unexplained result differences in the shadow run (every statement the suite sent is replayed on real PostgreSQL and the outcomes compared; `-Dlethe.record`, `ReplayRecordingTest`).

Method per suite: (1) baseline on real PostgreSQL 16.16 (zonky, no Docker; `ServeMain` starts it), (2) the same suite against a Lethe server with recording on, (3) replay the recording on PostgreSQL. Suites are fetched into the ignored `bench/` area; nothing from them is committed.

## Spring PetClinic (Apache-2.0), main branch, Spring Boot 4.2, `postgres` profile

| | Real PostgreSQL 16.16 | Lethe (PostgreSQL 16 profile) |
|---|---|---|
| Tests run | 83 (79 without the 4 that start their own Testcontainers database) | 79 |
| Failures | 1 | 1 (the same test) |
| Shadow replay | n/a | 366 recorded statements, 0 differ |

* The one failure on both servers is `ClinicServiceTests.shouldFindSingleOwnerWithPet`: the suite shares one persistent database and `PetClinicConcurrencyTests` leaves a pet behind that the next test does not expect. It is a property of running the suite on a shared database, not of the database. Without that test 78 of 78 pass on each.
* `PostgresIntegrationTests` and `MySqlIntegrationTests` start their own Docker containers and do not touch the database under test, so they are excluded from the Lethe run.
* **Bug found and fixed by this suite:** `PetClinicConcurrencyTests` (two simultaneous requests creating the same pet) failed on Lethe: two sessions that put the same unique key in at the same moment both succeeded (about half the time), because the check for a conflicting key and the entry of the new row into the key list were two steps. Fixed (check and claim are atomic per table, a writer still in progress is waited for, then the check repeats); regression tests `ConcurrentUniqueTest` and the script `unique-expression-index-petclinic-shape`; 300 stress rounds with 0 double wins after the fix, 54 of 100 before. The suite also showed that the DETAIL of a violation on an expression index printed the index name instead of the key; now identical to PostgreSQL (`UniqueDetailTest`).

## Spring Data examples (Apache-2.0), `jpa/*` and `jdbc/*` modules, Spring Boot 4.0.4

Method: each module's own tests, unmodified, run twice with the datasource pointed at (1) real PostgreSQL 16.16 and (2) a Lethe server (`-Dspring.datasource.url=...`, `-Dspring.test.database.replace=none`, `-Dspring.sql.init.mode=always`, the pgjdbc jar added to the test classpath). The per-test outcomes are compared, then Lethe's recording is replayed on PostgreSQL. These samples were written for embedded HSQLDB or H2, so many fail on real PostgreSQL as well (a table called `user`, HSQL-style DDL scripts); those tests tell us only that Lethe fails the same way.

| Module | Tests | Fail on PostgreSQL | Fail on Lethe | Outcome differences | Replayed statements, differing |
|---|---|---|---|---|---|
| jpa/example | 50 | 26 | 26 | none | 1,310, 0 |
| jpa/showcase | 11 | 0 | 0 | none | 188, 0 |
| jpa/interceptors | 1 | 0 | 0 | none | 39, 0 |
| jpa/vavr | 4 | 0 | 0 | none | 54, 0 |
| jpa/envers | 1 | 0 | 0 | none | 70, 0 |
| jdbc/composite-ids | 2 | 0 | 0 | none | 30, 0 |
| jdbc/singlequeryloading | 2 | 0 | 0 | none | 73, 0 |
| jpa/jpa21, jpa/query-by-example, jpa/security, jdbc/basics, jdbc/jooq, jdbc/immutables, jdbc/jmolecules | 8, 8, 5, 10, 1, 1, 2 | all | all | none | 15, 48, 56, 8, 4, 4, 8; 0 differ |
| jpa/deferred, jpa/multitenant, jdbc/howto, jdbc/mybatis | no tests run (multitenant records 150 statements, 0 differ) | | | | |

Totals: 106 tests run on both servers, the same outcome for every test. Of the 45 that pass on PostgreSQL, Lethe passes all 45 (100%); the other 61 fail identically on both. Recorded and replayed: 2,062 statements, 0 differ.

## Hibernate ORM (Apache-2.0) `hibernate-core` tests, `-Pdb=postgresql`

Method: the project's own Gradle build (`:hibernate-core:test -Pdb=postgresql`) with the database host pointed at (1) real PostgreSQL 16.16 and (2) a Lethe server that records every statement; subset of the test packages `id`, `locking`, `schemaupdate`, `tool`, `idgen`, `constraint`, `batch`, `type`, `hql` and `annotations`. Flyway's open-source repository ships no tests, and Liquibase's current sources are under the Functional Source License, which the evidence rules exclude; they are not used here.

| | Real PostgreSQL 16.16 | Lethe, first run | Lethe, after the fixes below |
|---|---|---|---|
| Test cases | 3,467 (3,211 pass, 256 skipped by the suite for this dialect, 0 fail) | 3,463 | 3,467 |
| Pass | 3,211 | 3,062 (95.3% of the 3,211) | **3,211 (100%)** |
| Fail | 0 | 145 | **0** |

**What the suite found in Lethe (all fixed, each with a regression test or corpus; 125 synthetic corpora, 218 scripts, 296 lock scenarios, fuzz and public scripts unchanged afterwards):**
* parameterised statements in a SERIALIZABLE or REPEATABLE READ transaction failed with an internal error (the read tracking evaluated `$n` without parameters): about 30 tests;
* `WITH ... SEARCH` and `CYCLE` clauses were refused; one refused statement made Hibernate discard its session factory and fail 64 more tests of the same class; now implemented as the server's rewrite does it (corpus `search-cycle-and-helpers`);
* a WITH query that a data-modifying sibling changes was evaluated again by the final SELECT (0 where the server gives the count of the rows it saw); a WITH query is now evaluated once per statement (`WithEvaluatedOnceTest`): 12 bulk-delete tests;
* a row that references itself through a foreign key was refused; a foreign key listing the referenced columns in another order than the unique key was refused; both accepted as the server does;
* `information_schema._pg_expandarray(...)` as a FROM item; a date with a zone offset or name as timestamp input (`'2000-02-02 +00'`);
* the shadow replay of the recorded run found different SQLSTATEs for names in a schema that does not exist (DDL: 3F000; `INSERT`, `UPDATE`, `DELETE`: 42P01): fixed with the corpus `missing-schema-errors`.

**Large objects (22 tests, the last failures): implemented.** `Blob` and `Clob` on `oid` columns use the server's large object functions through the driver's fastpath call. Lethe now has the `lo_*` functions, the `pg_largeobject` and `pg_largeobject_metadata` catalogs, the wire protocol's FunctionCall message and rollback of large object changes; checked against PostgreSQL with the corpus `large-objects` (48 statements, SQLSTATE exact) and a driver program (`docs/compat/large-objects.md` lists the differences: no `lo_import`/`lo_export`, uncommitted data visible to other sessions, no ACLs on large objects).

**Shadow replay of the final Lethe run** (135,504 recorded statements replayed on PostgreSQL, grouped by database): 79 statements differ in outcome, all explained: 27 clock values (two servers, two moments), 16 follow-on errors after an earlier replayed difference, 12 SERIALIZABLE tests whose concurrent sessions a serial replay cannot interleave, 11 parameters the replay sends untyped (PostgreSQL cannot infer their type, the real client sent types), 6 byte arrays printed differently by the replay's driver, 2 the session schema of a reused connection, and 5 others: one clock value, one untyped parameter, two follow-ons of an untyped parameter, and one real difference (`CREATE INDEX` on a view answered 55000 instead of 42809), fixed afterwards together with the same class of mistake in `ALTER TABLE`, `TRUNCATE`, `DROP SEQUENCE` and `COMMENT` (corpus `wrong-relation-kind-errors`). The replay of untyped parameters is a limit of the tool: the recorder does not yet keep the parameter type OIDs.

## Gate G2 result (2026-12-08)

| Half of the gate | Result |
|---|---|
| At least 95% of the selected suites' tests pass | Hibernate subset: 3,211 of 3,211 that pass on PostgreSQL (100%); Spring Data examples: 45 of 45 (100%, the other 61 fail identically on PostgreSQL); PetClinic: 78 of 78 comparable plus the same one failure on both servers |
| Zero unexplained result differences in the shadow run | 366 + 2,062 + 135,504 replayed statements; every difference explained above; none unexplained |

Not part of this run: Spring Batch, Spring Session JDBC and Quartz (their own tests start Docker databases and cannot be pointed at another server without patching), jOOQ, PostgreSQL 17 (the plan names PetClinic, Spring Data and Flyway for 17; the Hibernate subset and the examples have not been run on 17). Bugs found by these runs are fixed with corpora and tests; the suites themselves are not part of the repository.

## P3.6 evidence for 0.1.0 (2026-12-09): PostgreSQL 17, the WebAssembly parser, the Boot version matrix

All runs below use the WebAssembly parser (the default) and, for 17, the profile `-Dlethe.postgres.version=17` against a real PostgreSQL 17.12 (zonky binaries).

| Suite | Real PostgreSQL 17.12 | Lethe (17 profile) | Outcome differences |
|---|---|---|---|
| Hibernate ORM subset (same selection as above) | 3,211 pass, 256 skip | 3,211 pass, 256 skip | 0 (the only textual difference is a lambda identity hash in three test names) |
| Spring Data examples, 17 modules | 106 tests, same failures | 106 tests, same failures | 0 in every module |
| Spring PetClinic (`postgres` profile, `DDL=none`) | 79 tests, 1 failure | 79 tests, 1 failure (`ClinicServiceTests.shouldFindSingleOwnerWithPet`, the shared-database one) | 0 |
| Shadow replay of the recorded statements against the 17 oracle | n/a | PetClinic 367, showcase 188, vavr 54, envers 70, composite-ids 30, singlequeryloading 73 statements | 0 differ |

* **Spring Boot version matrix (starter sample tests: JDBC slice, JPA slice, Liquibase slice, reset between tests; 12 tests each, all pass on Lethe):** Boot 3.2.12 (Hibernate 6.4, Flyway 9), Boot 3.5.16 (Hibernate 6.6, Flyway 11), Boot 4.0.10, 4.1.3 and 4.2.0 (Hibernate 7). Boot 3.5 users need `org.flywaydb:flyway-database-postgresql` on the classpath: since Flyway 10 each database is a separate module (a Flyway matter, not a Lethe one). The Hibernate ORM subset itself was run against one Hibernate line (7.3.13, the one Boot 4 manages); Hibernate 6.x is covered by the starters' sample tests and the Spring Data examples (Boot 3.2.4 line) only.
* **PetClinic with the Boot 4 starter instead of an external server** (starter on the test classpath, `postgres` profile): 79 tests, 0 failures (the shared-database failure disappears because the starter resets the database after every test).
* **Recorder:** the recording now keeps the parameter type OIDs and the replay binds with them (previously untyped).
* **Not evidenced for 0.1.0:** Spring Batch, Spring Session JDBC and Quartz (their own tests start Docker databases), jOOQ, Flyway and Liquibase own test suites, PostgreSQL's regression suite, Hibernate 6 subset run, Windows and macOS Intel (CI only after the repository exists).
