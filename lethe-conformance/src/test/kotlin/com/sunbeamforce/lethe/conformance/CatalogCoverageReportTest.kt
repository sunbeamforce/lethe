// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.sql.Connection

/**
 * The catalog equivalence report (plan M10, E0.3): every table and view of `pg_catalog` and `information_schema` on real PostgreSQL, and whether Lethe has it and with
 * the same columns. A report, not a gate: it writes `target/catalog-coverage.json`, the input of `tools/catalog-coverage.py` (which renders docs/compat/catalog-coverage.md).
 */
class CatalogCoverageReportTest {
    private fun json(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "").replace("\t", " ") + "\""

    private fun columns(c: Connection, rel: String): Pair<List<String>?, String?> = try {
        c.createStatement().use { st -> st.executeQuery("select * from $rel limit 0").use { rs -> (1..rs.metaData.columnCount).map { rs.metaData.getColumnName(it) } to null } }
    } catch (e: Exception) { null to ((e as? java.sql.SQLException)?.sqlState ?: e.javaClass.simpleName) }

    @Test fun report() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val odb = oracle.createDatabase(); val ldb = lethe.createDatabase()
        try {
            val oc = odb.connect(); val lc = ldb.connect()
            val rels = oc.createStatement().use { st ->
                st.executeQuery("select n.nspname, c.relname, c.relkind from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname in ('pg_catalog', 'information_schema') and c.relkind in ('r', 'v') order by 1, 2").use { rs ->
                    buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getString(3))) }
                }
            }
            val rows = rels.map { (schema, name, kind) ->
                val rel = "$schema.\"$name\""
                val (oCols, oErr) = columns(oc, rel); val (lCols, lErr) = columns(lc, rel)
                val status = when {
                    oCols == null -> "oracle-unreadable"
                    lCols == null -> "missing"
                    lCols == oCols -> "same-columns"
                    else -> "different-columns"
                }
                val missing = if (oCols != null && lCols != null) oCols - lCols.toSet() else emptyList()
                val extra = if (oCols != null && lCols != null) lCols - oCols.toSet() else emptyList()
                buildString {
                    append("{\"schema\":").append(json(schema)).append(",\"name\":").append(json(name)).append(",\"kind\":").append(json(kind)).append(",\"status\":").append(json(status))
                    append(",\"oracleColumns\":").append(oCols?.size ?: -1).append(",\"letheColumns\":").append(lCols?.size ?: -1).append(",\"letheError\":").append(json(lErr ?: ""))
                    append(",\"missingColumns\":[").append(missing.joinToString(",") { json(it) }).append("],\"extraColumns\":[").append(extra.joinToString(",") { json(it) }).append("]}")
                }
            }
            File("target").also { it.mkdirs() }.resolve("catalog-coverage.json").writeText("{\"relations\":[" + rows.joinToString(",") + "]}")
            println("CATALOG ${rels.size} relations on the oracle")
            assertTrue(rels.isNotEmpty())
        } finally { odb.close(); ldb.close() }
    }
}
