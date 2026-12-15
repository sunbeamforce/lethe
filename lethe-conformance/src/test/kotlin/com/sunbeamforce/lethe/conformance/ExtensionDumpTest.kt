// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The extension half of the catalog registry generator (plan M10 W4d, ADR 0027): for each extension Lethe offers, creates it in a fresh database of the real oracle and writes
 * every catalog row that `CREATE EXTENSION` added (the objects have oids from 16384 up) as tab separated files (`target/extension-dump/<major>/<extension>/<relation>.tsv`).
 * `tools/extension-snapshot.py` turns them into Kotlin. Runs only with `-Dlethe.extension.dump=true`.
 */
class ExtensionDumpTest {
    private val extensions = listOf("btree_gin", "btree_gist", "citext", "hstore", "ltree", "pg_stat_statements", "pg_trgm", "pgcrypto", "tablefunc", "unaccent", "uuid-ossp")
    /** Relation to the condition that picks the rows an extension added. */
    private val relations = linkedMapOf(
        "pg_extension" to "oid >= 16384", "pg_proc" to "oid >= 16384", "pg_type" to "oid >= 16384", "pg_operator" to "oid >= 16384", "pg_cast" to "oid >= 16384",
        "pg_aggregate" to "aggfnoid >= 16384", "pg_opclass" to "oid >= 16384", "pg_opfamily" to "oid >= 16384", "pg_amop" to "oid >= 16384", "pg_amproc" to "oid >= 16384",
        "pg_class" to "oid >= 16384", "pg_attribute" to "attrelid >= 16384", "pg_index" to "indexrelid >= 16384", "pg_rewrite" to "oid >= 16384",
        "pg_description" to "objoid >= 16384", "pg_depend" to "objid >= 16384 or refobjid >= 16384", "pg_collation" to "oid >= 16384", "pg_conversion" to "oid >= 16384",
        "pg_ts_config" to "oid >= 16384", "pg_ts_dict" to "oid >= 16384", "pg_ts_template" to "oid >= 16384", "pg_ts_parser" to "oid >= 16384")

    private fun escape(s: String?) = if (s == null) "\\N" else s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    @Test fun dump() {
        assumeTrue(System.getProperty("lethe.extension.dump") == "true")
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        var major = ""
        for (ext in extensions) {
            val db = oracle.createDatabase()
            try {
                val c = db.connect()
                val version = c.createStatement().use { st -> st.executeQuery("show server_version").use { rs -> rs.next(); rs.getString(1) } }
                major = version.substringBefore('.').substringBefore(' ')
                try { c.createStatement().use { it.execute("create extension \"$ext\"") } } catch (e: Exception) { println("EXTENSION $ext on $major unavailable: ${e.message?.lines()?.first()}"); continue }
                val dir = File("target/extension-dump/$major/$ext").also { it.mkdirs() }
                for ((rel, cond) in relations) {
                    val cols = c.createStatement().use { st -> st.executeQuery("select * from $rel limit 0").use { rs -> (1..rs.metaData.columnCount).map { rs.metaData.getColumnName(it) } } }
                    val types = c.createStatement().use { st -> st.executeQuery("select a.attname, format_type(a.atttypid, a.atttypmod) from pg_attribute a where a.attrelid = '$rel'::regclass and a.attnum > 0 and not a.attisdropped").use { rs ->
                        buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } } }
                    val select = cols.joinToString(", ") { if (types[it] == "regproc") "\"$it\"::oid::text" else "\"$it\"::text" }
                    File(dir, "$rel.tsv").bufferedWriter().use { out ->
                        out.write(cols.joinToString("\t")); out.newLine()
                        out.write(cols.joinToString("\t") { types[it] ?: "text" }); out.newLine()
                        c.createStatement().use { st -> st.executeQuery("select $select from $rel where $cond order by ${(1..minOf(cols.size, 4)).joinToString(", ")}").use { rs ->
                            while (rs.next()) { out.write((1..cols.size).joinToString("\t") { escape(rs.getString(it)) }); out.newLine() }
                        } }
                    }
                }
                println("EXTENSION DUMP $ext $version -> ${dir.path}")
            } finally { db.close() }
        }
    }
}
