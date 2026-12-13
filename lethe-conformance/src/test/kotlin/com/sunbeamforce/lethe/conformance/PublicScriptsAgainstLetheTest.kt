// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.testkit.CaseReport
import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.SqlTarget
import com.sunbeamforce.lethe.testkit.Strictness
import org.junit.jupiter.api.Test
import java.io.File

/** The public schema scripts (Spring Batch, Spring Session, Quartz, PetClinic) on real Postgres 16 and on Lethe; every divergence is printed. */
class PublicScriptsAgainstLetheTest {
    private val corpus = listOf("lethe-bench/corpus", "../lethe-bench/corpus", "corpus").map(::File).first { it.exists() }

    @Test fun report() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val files = listOf("spring-batch", "spring-session", "quartz", "petclinic").flatMap { d -> corpus.resolve(d).listFiles { f -> f.extension == "sql" }!!.sortedBy { it.name }.map { d to it } }
            .filter { !it.second.name.contains("drop") }
        var diverging = 0
        for ((dir, f) in files) {
            val dbs = mutableListOf<BenchDatabase>()
            fun t(c: com.sunbeamforce.lethe.bench.Candidate) = SqlTarget { c.createDatabase().also { dbs += it }.connect() }
            val r: CaseReport = try { Differential.diff("$dir/${f.name}", f.readText(), t(oracle), t(lethe), Strictness.STRICT) }
            catch (e: Exception) { CaseReport("$dir/${f.name}", 0, listOf(com.sunbeamforce.lethe.testkit.Difference(0, "(harness)", "harness error", "", e.toString().take(200)))) }
            finally { dbs.forEach { runCatching { it.close() } } }
            if (r.diverges) diverging++
            println("PUBLIC $dir/${f.name}: ${if (r.diverges) "diverges in ${r.differences.size} of ${r.statements}; first: [${r.differences.first().rule}] ${r.differences.first().sql.take(100)} | ${r.differences.first().target.take(150)}" else "same (${r.statements} statements)"}")
        }
        println("PUBLIC $diverging of ${files.size} scripts diverge")
        org.junit.jupiter.api.Assertions.assertEquals(0, diverging, "public scripts that diverge from Postgres 16")
        schemaMatches(oracle, lethe)
    }

    /** After all public scripts: tables, columns, constraints and indexes as the information schema reports them must be identical. */
    private fun schemaMatches(oracle: com.sunbeamforce.lethe.bench.Candidate, lethe: com.sunbeamforce.lethe.bench.Candidate) {
        val queries = listOf(
            "tables" to "select table_schema, table_name, table_type from information_schema.tables where table_schema = 'public' order by 1, 2, 3",
            "columns" to "select table_name, column_name, ordinal_position, column_default, is_nullable, data_type, character_maximum_length, numeric_precision, numeric_scale, is_identity from information_schema.columns where table_schema = 'public' order by 1, 3",
            "constraints" to "select table_name, constraint_name, constraint_type from information_schema.table_constraints where table_schema = 'public' and constraint_type in ('PRIMARY KEY', 'FOREIGN KEY', 'UNIQUE') order by 1, 2",
            "keys" to "select table_name, constraint_name, column_name, ordinal_position from information_schema.key_column_usage where table_schema = 'public' order by 1, 2, 4",
            "indexes" to "select tablename, indexname, indexdef from pg_catalog.pg_indexes where schemaname = 'public' order by 1, 2",
        )
        val dbs = mutableListOf<BenchDatabase>()
        try {
            val conns = listOf(oracle, lethe).map { c -> c.createDatabase().also { dbs += it }.connect() }
            for (c in conns) for ((dir, f) in listOf("spring-batch", "spring-session", "quartz", "petclinic").flatMap { d -> corpus.resolve(d).listFiles { x -> x.extension == "sql" }!!.sortedBy { it.name }.map { d to it } }.filter { it.second.name.let { n -> !n.contains("drop") && !n.contains("migration") && !n.contains("data") } })
                c.createStatement().use { st -> Differential.split(f.readText()).forEach { sql -> runCatching { st.execute(sql) } } }
            var bad = 0
            for ((name, q) in queries) {
                val rows = conns.map { c -> c.createStatement().use { st -> st.executeQuery(q).use { rs -> val n = rs.metaData.columnCount; generateSequence { if (rs.next()) (1..n).map { rs.getString(it) } else null }.toList() } } }
                val same = rows[0] == rows[1]
                println("PUBLICSCHEMA $name: ${if (same) "same (${rows[0].size} rows)" else "DIFFERS: oracle ${rows[0].size} rows, lethe ${rows[1].size}; first missing ${(rows[0] - rows[1].toSet()).firstOrNull()} extra ${(rows[1] - rows[0].toSet()).firstOrNull()}"}")
                if (!same) bad++
            }
            org.junit.jupiter.api.Assertions.assertEquals(0, bad, "information_schema views that differ after the public scripts")
        } finally { dbs.forEach { runCatching { it.close() } } }
    }
}
