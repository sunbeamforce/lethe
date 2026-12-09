// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.bench.BenchDatabase
import jakarta.persistence.LockModeType
import liquibase.Liquibase
import liquibase.database.DatabaseFactory
import liquibase.database.jvm.JdbcConnection
import liquibase.resource.DirectoryResourceAccessor
import org.flywaydb.core.Flyway
import org.hibernate.Session
import org.hibernate.SessionFactory
import org.hibernate.cfg.Configuration
import java.io.File
import java.nio.file.Files

/** One real-client scenario: runs against a fresh database and returns a short note, or throws on failure. */
class Scenario(val client: String, val name: String, val run: (BenchDatabase) -> String)

private val ALL = listOf(Owner::class.java, Pet::class.java, Doc::class.java, Tagged::class.java, Stamp::class.java)

private fun sessionFactory(db: BenchDatabase, hbm2ddl: String, entities: List<Class<*>> = ALL): SessionFactory {
    val cfg = Configuration()
    cfg.setProperty("jakarta.persistence.jdbc.url", db.jdbcUrl)
    cfg.setProperty("jakarta.persistence.jdbc.user", db.user)
    cfg.setProperty("jakarta.persistence.jdbc.password", db.password)
    cfg.setProperty("hibernate.hbm2ddl.auto", hbm2ddl)
    cfg.setProperty("hibernate.connection.pool_size", "3")
    entities.forEach { cfg.addAnnotatedClass(it) }
    return cfg.buildSessionFactory()
}

private fun <T> SessionFactory.tx(f: (Session) -> T): T = openSession().use { s ->
    val t = s.beginTransaction()
    try { f(s).also { t.commit() } } catch (e: Throwable) { runCatching { t.rollback() }; throw e }
}

private fun rootCause(e: Throwable): Throwable { var c = e; while (c.cause != null && c.cause !== c) c = c.cause!!; return c }

private fun newOwner(email: String, name: String, vararg pets: String) = Owner().also { o ->
    o.email = email; o.name = name
    pets.forEach { p -> o.pets.add(Pet().also { it.name = p; it.owner = o; it.birthDate = java.time.LocalDate.of(2020, 1, 1) }) }
}

private val corpus: File = listOf(File("corpus"), File("../lethe-bench/corpus"), File("lethe-bench/corpus")).first { it.exists() }

private fun flyway(db: BenchDatabase, dir: File): Flyway =
    Flyway.configure().dataSource(db.jdbcUrl, db.user, db.password).locations("filesystem:${dir.absolutePath}").load()

private fun withMigrations(vararg files: Pair<String, String>, body: (File) -> String): String {
    val dir = Files.createTempDirectory("lethe-flyway").toFile()
    try { files.forEach { (n, content) -> File(dir, n).writeText(content) }; return body(dir) } finally { dir.deleteRecursively() }
}

val scenarios: List<Scenario> = listOf(
    // ---------------- Hibernate ----------------
    Scenario("hibernate", "schema-create-then-validate") { db ->
        sessionFactory(db, "create").close()
        sessionFactory(db, "validate").close()
        "created, then validated by a second SessionFactory"
    },
    Scenario("hibernate", "crud-identity-and-sequence-ids") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            val id = sf.tx { s -> val o = newOwner("a@x.io", "Ann", "rex", "tom"); s.persist(o); o.id!! }
            sf.tx { s -> val o = s.find(Owner::class.java, id)!!; o.name = "Ann B"; o.pets.removeAt(0) }
            val n = sf.tx { s -> s.find(Owner::class.java, id)!!.pets.size }
            check(n == 1) { "expected 1 pet, got $n" }
            sf.tx { s -> s.remove(s.find(Owner::class.java, id)!!) }
            "persist/update/orphan-remove/delete ok"
        }
    },
    Scenario("hibernate", "jpql-joins-paging-aggregates") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            sf.tx { s -> (1..25).forEach { s.persist(newOwner("o$it@x.io", "Owner $it", "p$it")) } }
            sf.tx { s ->
                val page = s.createQuery("select distinct o from Owner o join fetch o.pets where lower(o.name) like :n order by o.id", Owner::class.java)
                    .setParameter("n", "owner 1%").resultList
                val paged = s.createQuery("from Owner o order by o.name", Owner::class.java).setFirstResult(5).setMaxResults(10).resultList
                val agg = s.createQuery("select count(p), min(p.birthDate) from Pet p where p.owner.id in (:ids)", Array<Any>::class.java).setParameter("ids", listOf(1L, 2L, 3L)).singleResult
                check(paged.size == 10) { "paging returned ${paged.size}" }
                "fetch-join ${page.size}, page ${paged.size}, aggregate ${agg[0]}"
            }
        }
    },
    Scenario("hibernate", "unique-violation-is-sqlstate-23") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            sf.tx { s -> s.persist(newOwner("dup@x.io", "A")) }
            val e = runCatching { sf.tx { s -> s.persist(newOwner("dup@x.io", "B")) } }.exceptionOrNull() ?: error("duplicate was accepted")
            val state = (rootCause(e) as? java.sql.SQLException)?.sqlState
            check(state?.startsWith("23") == true) { "SQLSTATE was $state (Spring maps class 23 to DataIntegrityViolation)" }
            "SQLSTATE $state"
        }
    },
    Scenario("hibernate", "optimistic-lock-conflict") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            val id = sf.tx { s -> val o = newOwner("v@x.io", "V"); s.persist(o); o.id!! }
            val s1 = sf.openSession(); val s2 = sf.openSession()
            try {
                val t1 = s1.beginTransaction(); val t2 = s2.beginTransaction()
                s1.find(Owner::class.java, id)!!.name = "one"; s2.find(Owner::class.java, id)!!.name = "two"
                t1.commit(); s1.close()
                val e = runCatching { t2.commit() }.exceptionOrNull() ?: error("stale update was accepted")
                "conflict detected: ${e.javaClass.simpleName}"
            } finally { s1.close(); s2.close() }
        }
    },
    Scenario("hibernate", "pessimistic-write-skip-locked") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            sf.tx { s -> (1..3).forEach { s.persist(newOwner("l$it@x.io", "L$it")) } }
            sf.tx { s ->
                val rows = s.createQuery("from Owner o order by o.id", Owner::class.java)
                    .setLockMode(LockModeType.PESSIMISTIC_WRITE).setHint("jakarta.persistence.lock.timeout", -2).setMaxResults(2).resultList
                "locked ${rows.size} rows with SKIP LOCKED"
            }
        }
    },
    Scenario("hibernate", "json-column") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            val id = sf.tx { s -> val d = Doc(); d.attrs = mapOf("k" to "v", "n" to 3); s.persist(d); d.id!! }
            val d = sf.tx { s -> s.find(Doc::class.java, id)!! }
            check(d.attrs?.get("k") == "v") { "json round trip lost data: ${d.attrs}" }
            "json round trip ok"
        }
    },
    Scenario("hibernate", "array-column") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            val id = sf.tx { s -> val t = Tagged(); t.tags = arrayOf("a", "b"); s.persist(t); t.id!! }
            val t = sf.tx { s -> s.find(Tagged::class.java, id)!! }
            check(t.tags?.toList() == listOf("a", "b")) { "array round trip: ${t.tags?.toList()}" }
            "array round trip ok"
        }
    },
    Scenario("hibernate", "instant-and-offsetdatetime") { db ->
        sessionFactory(db, "create-drop").use { sf ->
            val at = java.time.Instant.parse("2026-03-01T12:00:00Z"); val off = java.time.OffsetDateTime.parse("2026-03-01T12:00:00+06:00")
            val id = sf.tx { s -> val x = Stamp(); x.at = at; x.offsetAt = off; s.persist(x); x.id!! }
            val x = sf.tx { s -> s.find(Stamp::class.java, id)!! }
            check(x.at == at) { "Instant changed: ${x.at}" }
            check(x.offsetAt?.toInstant() == off.toInstant()) { "OffsetDateTime changed instant: ${x.offsetAt}" }
            "instants preserved"
        }
    },
    // ---------------- Flyway ----------------
    Scenario("flyway", "migrate-spring-and-quartz-schemas") { db ->
        val batch = File(corpus, "spring-batch/schema-postgresql.sql").readText()
        val session = File(corpus, "spring-session/schema-postgresql.sql").readText()
        val quartz = File(corpus, "quartz/tables_postgres.sql").readText()
        withMigrations("V1__batch.sql" to batch, "V2__session.sql" to session, "V3__quartz.sql" to quartz) { dir ->
            val r = flyway(db, dir).migrate(); val v = flyway(db, dir).also { it.validate() }
            "applied ${r.migrationsExecuted} migrations, validate ok"
        }
    },
    Scenario("flyway", "migrate-timestamptz-alias") { db ->
        withMigrations("V1__base.sql" to "create table acct (id bigserial primary key, email text not null, created timestamptz default now());") { dir ->
            "applied ${flyway(db, dir).migrate().migrationsExecuted} migration" }
    },
    Scenario("flyway", "migrate-partial-unique-index") { db ->
        withMigrations(
            "V1__base.sql" to "create table acct (id bigint primary key, email text not null, deleted_at timestamp with time zone);",
            "V2__unique_active.sql" to "create unique index ux_acct_email_active on acct (lower(email)) where deleted_at is null;",
            "V3__prove.sql" to "insert into acct values (1, 'A@x.io', null); insert into acct values (2, 'a@x.io', now());",
        ) { dir ->
            val n = flyway(db, dir).migrate().migrationsExecuted
            // the index must now reject a second active row with the same lower(email)
            val rejected = db.connect().use { c -> runCatching { c.createStatement().execute("insert into acct values (3, 'a@X.io', null)") }.isFailure }
            check(rejected) { "duplicate active email was accepted: the partial unique index is not enforced" }
            "applied $n migrations and the index enforces uniqueness"
        }
    },
    Scenario("flyway", "migrate-do-block") { db ->
        withMigrations(
            "V1__base.sql" to "create table acct (id bigint primary key);",
            "V2__backfill.sql" to "do \$\$ begin if not exists (select 1 from information_schema.tables where table_name = 'audit') then create table audit (id int); end if; end \$\$;",
        ) { dir -> "applied ${flyway(db, dir).migrate().migrationsExecuted} migrations" }
    },
    Scenario("flyway", "info-validate-and-repeat-migrate") { db ->
        withMigrations("V1__a.sql" to "create table t1 (id int primary key);", "V2__b.sql" to "create table t2 (id int primary key, t1_id int references t1(id));") { dir ->
            val fw = flyway(db, dir)
            val first = fw.migrate().migrationsExecuted
            val infos = fw.info().all().size
            fw.validate()
            val second = flyway(db, dir).migrate().migrationsExecuted
            check(first == 2 && second == 0) { "first=$first second=$second" }
            "applied $first, info shows $infos, validate ok, repeat applied $second"
        }
    },
    // ---------------- pgjdbc metadata (what ORMs, pools and tools ask) ----------------
    Scenario("pgjdbc", "databasemetadata") { db ->
        db.connect().use { c ->
            c.createStatement().use { st ->
                st.execute("create table meta_parent (id bigint primary key, name varchar(50) not null)")
                st.execute("create table meta_child (id bigserial primary key, parent_id bigint not null references meta_parent(id), note text)")
                st.execute("create unique index ux_meta_parent_name on meta_parent (name)")
            }
            val md = c.metaData
            val tables = md.getTables(null, "public", "%", arrayOf("TABLE")).use { rs -> generateSequence { if (rs.next()) rs.getString("TABLE_NAME") else null }.toList() }
            check(tables.containsAll(listOf("meta_parent", "meta_child"))) { "tables: $tables" }
            val cols = md.getColumns(null, "public", "meta_child", "%").use { rs -> generateSequence { if (rs.next()) rs.getString("COLUMN_NAME") else null }.toList() }
            check(cols == listOf("id", "parent_id", "note")) { "columns: $cols" }
            val pk = md.getPrimaryKeys(null, "public", "meta_child").use { rs -> generateSequence { if (rs.next()) rs.getString("COLUMN_NAME") else null }.toList() }
            val fk = md.getImportedKeys(null, "public", "meta_child").use { rs -> generateSequence { if (rs.next()) rs.getString("PKTABLE_NAME") else null }.toList() }
            val idx = md.getIndexInfo(null, "public", "meta_parent", false, false).use { rs -> generateSequence { if (rs.next()) rs.getString("INDEX_NAME") else null }.toList() }
            md.getSchemas().use { rs -> while (rs.next()) rs.getString(1) }
            md.getTypeInfo().use { rs -> while (rs.next()) rs.getString(1) }
            md.getTableTypes().use { rs -> while (rs.next()) rs.getString(1) }
            "tables ${tables.size}, columns ${cols.size}, pk $pk, fk to $fk, indexes ${idx.size}, product ${md.databaseProductName} ${md.databaseMajorVersion}"
        }
    },
    // ---------------- Liquibase ----------------
    Scenario("liquibase", "update-formatted-sql") { db ->
        val dir = Files.createTempDirectory("lethe-lb").toFile()
        try {
            File(dir, "changelog.sql").writeText("""
                --liquibase formatted sql
                --changeset lethe:1
                create table item (id bigint primary key, name varchar(100) not null, price numeric(10,2));
                --changeset lethe:2
                create index ix_item_name on item (name);
                --changeset lethe:3
                insert into item values (1, 'a', 9.99);
            """.trimIndent())
            liquibaseUpdate(db, dir, "changelog.sql")
        } finally { dir.deleteRecursively() }
    },
    Scenario("liquibase", "update-xml-typical-types") { db ->
        val dir = Files.createTempDirectory("lethe-lb").toFile()
        try {
            File(dir, "changelog.xml").writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                    xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog http://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-latest.xsd">
                  <changeSet id="1" author="lethe">
                    <createTable tableName="account">
                      <column name="id" type="bigint" autoIncrement="true"><constraints primaryKey="true"/></column>
                      <column name="uid" type="uuid"/>
                      <column name="active" type="boolean" defaultValueBoolean="true"/>
                      <column name="created" type="timestamp with time zone" defaultValueComputed="now()"/>
                      <column name="email" type="varchar(200)"><constraints nullable="false" unique="true"/></column>
                      <column name="notes" type="text"/>
                    </createTable>
                  </changeSet>
                  <changeSet id="2" author="lethe">
                    <addColumn tableName="account"><column name="score" type="numeric(8,2)" defaultValueNumeric="0"/></addColumn>
                    <createIndex tableName="account" indexName="ix_account_created"><column name="created"/></createIndex>
                  </changeSet>
                </databaseChangeLog>
            """.trimIndent())
            liquibaseUpdate(db, dir, "changelog.xml")
        } finally { dir.deleteRecursively() }
    },
)

private fun liquibaseUpdate(db: BenchDatabase, dir: File, changelog: String): String =
    db.connect().use { c ->
        val lb = Liquibase(changelog, DirectoryResourceAccessor(dir), DatabaseFactory.getInstance().findCorrectDatabaseImplementation(JdbcConnection(c)))
        lb.update("")
        "update applied on ${lb.database.databaseProductName}"
    }
