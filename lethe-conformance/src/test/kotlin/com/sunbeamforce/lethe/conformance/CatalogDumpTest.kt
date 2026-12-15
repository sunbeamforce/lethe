// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The first half of the catalog registry generator (plan M10 W4, ADR 0027): reads the built-in rows of the system catalogs from the real PostgreSQL oracle with ordinary
 * `SELECT`s and writes them as tab separated files, one directory per major (`target/catalog-dump/<major>/<relation>.tsv`, first line the column names, `\N` for NULL).
 * `tools/catalog-snapshot.py` turns the four majors into the Kotlin declarations. Runs only with `-Dlethe.catalog.dump=true`; it is a generator, not a test of Lethe.
 */
class CatalogDumpTest {
    private val relations = listOf("pg_proc", "pg_operator", "pg_cast", "pg_aggregate", "pg_language", "pg_am", "pg_opclass", "pg_opfamily", "pg_amop", "pg_amproc", "pg_collation", "pg_ts_config",
        "pg_ts_config_map", "pg_ts_dict", "pg_ts_parser", "pg_ts_template", "pg_conversion", "pg_type", "pg_description", "pg_class", "pg_attribute", "pg_index", "pg_database", "pg_rewrite", "pg_constraint", "pg_extension", "pg_depend", "pg_event_trigger", "pg_foreign_data_wrapper", "pg_foreign_server", "pg_foreign_table", "pg_publication", "pg_publication_namespace", "pg_publication_rel", "pg_range", "pg_shdescription", "pg_subscription", "pg_subscription_rel", "pg_tablespace", "pg_user_mapping", "pg_init_privs", "pg_seclabel", "pg_shseclabel", "pg_transform")

    private fun escape(s: String?) = if (s == null) "\\N" else s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    @Test fun dump() {
        assumeTrue(System.getProperty("lethe.catalog.dump") == "true")
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val db = oracle.createDatabase()
        try {
            val c = db.connect()
            val version = c.createStatement().use { st -> st.executeQuery("show server_version").use { rs -> rs.next(); rs.getString(1) } }
            val major = version.substringBefore('.').substringBefore(' ')
            val dir = File("target/catalog-dump/$major").also { it.mkdirs() }
            File(dir, "VERSION").writeText(version + "\n")
            for (rel in relations) {
                val where = when (rel) { "pg_description" -> " where objoid < 16384"; "pg_class" -> " where oid < 16384"; "pg_attribute" -> " where attrelid < 16384"; "pg_index" -> " where indexrelid < 16384"; "pg_database", "pg_rewrite" -> " where false"; "pg_depend" -> " where refclassid = 3079 and deptype = 'e' and objid < 16384"; "pg_constraint" -> " where conrelid < 16384 and conrelid > 0"; else -> "" }
                val cols = c.createStatement().use { st -> st.executeQuery("select * from $rel limit 0").use { rs -> (1..rs.metaData.columnCount).map { rs.metaData.getColumnName(it) } } }
                val types = c.createStatement().use { st -> st.executeQuery("select a.attname, format_type(a.atttypid, a.atttypmod) from pg_attribute a where a.attrelid = '$rel'::regclass and a.attnum > 0 and not a.attisdropped order by a.attnum").use { rs ->
                    buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } } }
                // a regproc is dumped as its oid (its name is ambiguous for overloaded functions); the registry shows it as the name again
                val select = cols.joinToString(", ") { if (types[it] == "regproc") "\"$it\"::oid::text" else "\"$it\"::text" }
                val order = (1..minOf(cols.size, 4)).joinToString(", ")          // the first columns identify a row (oid, or the keys of a link table)
                File(dir, "$rel.tsv").bufferedWriter().use { out ->
                    out.write(cols.joinToString("\t")); out.newLine()
                    out.write(cols.joinToString("\t") { types[it] ?: "text" }); out.newLine()          // the second line: the type of each column
                    c.createStatement().use { st -> st.executeQuery("select $select from $rel$where order by $order").use { rs ->
                        while (rs.next()) { out.write((1..cols.size).joinToString("\t") { escape(rs.getString(it)) }); out.newLine() }
                    } }
                }
            }
            println("CATALOG DUMP $version -> ${dir.path}")
        } finally { db.close() }
    }
}
