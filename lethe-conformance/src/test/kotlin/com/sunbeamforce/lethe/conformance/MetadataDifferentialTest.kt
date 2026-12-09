// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.ResultSet

/**
 * Runs pgjdbc's DatabaseMetaData calls against real Postgres 16 and Lethe on the same small schema and compares the result sets
 * (column labels, and rows as text, sorted). Prints every difference; asserts none once the call is in scope.
 */
class MetadataDifferentialTest {
    private val schema = listOf(
        "create table meta_parent (id bigint primary key, name varchar(50) not null, price numeric(10,2) default 1.5, created timestamptz default now(), flag boolean default true)",
        "create table meta_child (id bigserial primary key, parent_id bigint not null references meta_parent(id) on delete cascade, note text, code char(3) default 'abc', amount int default 7)",
        "create unique index ux_meta_parent_name on meta_parent (name)", "create index ix_meta_child_note on meta_child (note)",
        "create table meta_pair (a int, b int, c text, primary key (a, b), unique (c))",
        "create temp table meta_temp (id serial primary key, v int not null default 3, w text unique)", "create index ix_meta_temp_v on meta_temp (v)", "create temp view meta_temp_v as select id, v from meta_temp",
    )

    private var dbName = ""
    private fun rows(rs: ResultSet): Pair<List<String>, List<List<String>>> {
        val md = rs.metaData; val labels = (1..md.columnCount).map { md.getColumnLabel(it) + ":" + md.getColumnTypeName(it) }
        val out = ArrayList<List<String>>()
        while (rs.next()) out += (1..md.columnCount).map { (rs.getString(it) ?: "<null>").replace(dbName, "<db>").replace(Regex("pg_(toast_)?temp_[0-9]+"), "pg_$1temp_N") }
        return labels to out.sortedBy { it.joinToString("|") }
    }

    private fun tempSchema(c: Connection): String = c.createStatement().use { st -> st.executeQuery("select nspname from pg_namespace where oid = pg_my_temp_schema()").use { rs -> rs.next(); rs.getString(1) } }

    private fun calls(c: Connection): Map<String, () -> ResultSet> { val m = c.metaData; return linkedMapOf(
        "getTables" to { m.getTables(null, "public", "%", arrayOf("TABLE")) },
        "getTables-all-types" to { m.getTables(null, "public", "meta%", null) },
        "getColumns" to { m.getColumns(null, "public", "meta%", "%") },
        "getPrimaryKeys" to { m.getPrimaryKeys(null, "public", "meta_pair") },
        "getPrimaryKeys-child" to { m.getPrimaryKeys(null, "public", "meta_child") },
        "getImportedKeys" to { m.getImportedKeys(null, "public", "meta_child") },
        "getExportedKeys" to { m.getExportedKeys(null, "public", "meta_parent") },
        "getIndexInfo" to { m.getIndexInfo(null, "public", "meta_parent", false, false) },
        "getIndexInfo-unique" to { m.getIndexInfo(null, "public", "meta_parent", true, false) },
        "getSchemas" to { m.schemas }, "getCatalogs" to { m.catalogs }, "getTableTypes" to { m.tableTypes },
        "getUniqueIndexes" to { m.getIndexInfo(null, "public", "meta_pair", true, false) },
        "getTables-temporary" to { m.getTables(null, null, "meta_temp%", arrayOf("TEMPORARY TABLE", "TEMPORARY VIEW")) },
        "getTables-temp-all-types" to { m.getTables(null, null, "meta_temp%", null) },
        "getColumns-temp" to { m.getColumns(null, null, "meta_temp", "%") },
        "getPrimaryKeys-temp" to { m.getPrimaryKeys(null, tempSchema(c), "meta_temp") },
        "getIndexInfo-temp" to { m.getIndexInfo(null, tempSchema(c), "meta_temp", false, false) },
        "getTables-public-excludes-temp" to { m.getTables(null, "public", "meta_temp%", null) },
    ) }

    @Test fun compare() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val dbs = mutableListOf<BenchDatabase>()
        try {
            val o = oracle.createDatabase().also { dbs += it }.connect(); val l = lethe.createDatabase().also { dbs += it }.connect()
            for (c in listOf(o, l)) c.createStatement().use { st -> schema.forEach { st.execute(it) } }
            val oc = calls(o); val lc = calls(l)
            fun db(c: Connection) = c.catalog
            var bad = 0
            for ((name, call) in oc) {
                dbName = db(o)
                val exp = try { rows(call()) } catch (e: Exception) { println("METADATA $name: ORACLE FAILED ${e.message?.take(120)}"); continue }
                dbName = db(l)
                val act = try { rows(lc.getValue(name)()) } catch (e: Throwable) { bad++; println("METADATA $name: LETHE FAILED ${e.javaClass.simpleName}: ${e.message?.lineSequence()?.first()?.take(200)}"); continue }
                if (exp == act) { println("METADATA $name: same (${exp.second.size} rows)"); continue }
                bad++
                if (exp.first != act.first) println("METADATA $name: LABELS differ\n   oracle ${exp.first}\n   lethe  ${act.first}")
                val missing = exp.second - act.second.toSet(); val extra = act.second - exp.second.toSet()
                println("METADATA $name: ${exp.second.size} oracle rows, ${act.second.size} lethe rows; ${missing.size} missing, ${extra.size} extra")
                missing.take(3).forEach { println("   missing $it") }; extra.take(3).forEach { println("   extra   $it") }
            }
            println("METADATA total differing calls: $bad")
            org.junit.jupiter.api.Assertions.assertEquals(0, bad, "DatabaseMetaData calls that differ from Postgres 16")
        } finally { dbs.forEach { runCatching { it.close() } } }
    }
}
