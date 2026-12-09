// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Test
import java.io.File

/**
 * First look at the corpus: applies every schema script (not drops, not migrations that need an old schema) to a fresh
 * database of the real-Postgres oracle and of H2, and prints pass/fail per script. Informal; the controlled comparison
 * is the differential harness (WP5).
 */
class CorpusFirstLookTest {
    private fun statements(script: String): List<String> =
        script.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            .split(";").map { it.trim() }.filter { it.isNotEmpty() }

    private fun apply(c: Candidate, file: File): String {
        c.createDatabase().use { db ->
            db.connect().use { conn ->
                var n = 0
                for (s in statements(file.readText())) {
                    try { conn.createStatement().use { it.execute(s) }; n++ }
                    catch (e: Exception) { return "FAIL after $n ok: ${e.message?.lineSequence()?.first()?.take(110)} <= ${s.lineSequence().first().take(60)}" }
                }
                return "ok ($n statements)"
            }
        }
    }

    /** table.column -> data type (lower-cased) for the public schema, read from information_schema. */
    private fun columns(c: Candidate, file: File): Map<String, String> {
        c.createDatabase().use { db ->
            db.connect().use { conn ->
                for (s in statements(file.readText())) conn.createStatement().use { it.execute(s) }
                val sql = "select lower(table_name), lower(column_name), lower(data_type) from information_schema.columns " +
                    "where lower(table_schema) in ('public') order by 1, 2"
                return conn.createStatement().use { st -> st.executeQuery(sql).use { rs ->
                    buildMap { while (rs.next()) put(rs.getString(1) + "." + rs.getString(2), rs.getString(3)) }
                } }
            }
        }
    }

    @Test
    fun schemaTypesOracleVsH2() {
        val corpus = File("corpus").takeIf { it.exists() } ?: File("lethe-bench/corpus")
        val files = corpus.walkTopDown().filter { it.isFile && it.extension == "sql" }
            .filter { !it.name.contains("drop") && !it.name.contains("migration") }.sortedBy { it.path }.toList()
        val oracle = ZonkyCandidate(tuned = true).also { it.start() }
        val h2 = H2Candidate().also { it.start() }
        try {
            for (f in files) {
                // data-only scripts (inserts without their schema) cannot run on an empty database: skip them, this is an exploratory look
                val (pg, hh) = try { columns(oracle, f) to columns(h2, f) } catch (e: Exception) { println("TYPES ${f.relativeTo(corpus)} | skipped: ${e.message?.lineSequence()?.firstOrNull { it.isNotBlank() }}"); continue }
                val diffs = (pg.keys + hh.keys).sorted().filter { pg[it] != hh[it] }
                println("TYPES ${f.relativeTo(corpus)} | columns pg=${pg.size} h2=${hh.size} | differing=${diffs.size}")
                diffs.take(12).forEach { println("TYPES   $it  pg=${pg[it]}  h2=${hh[it]}") }
            }
        } finally { oracle.close() }
    }

    @Test
    fun corpusOnOracleAndH2() {
        val corpus = File("corpus").takeIf { it.exists() } ?: File("lethe-bench/corpus")
        val files = corpus.walkTopDown().filter { it.isFile && it.extension == "sql" }
            .filter { !it.name.contains("drop") && !it.name.contains("migration") }.sortedBy { it.path }.toList()
        val oracle = ZonkyCandidate(tuned = true).also { it.start() }
        val h2 = H2Candidate().also { it.start() }
        try {
            for (f in files) {
                println("CORPUS ${f.relativeTo(corpus)} | postgres16: ${apply(oracle, f)} | h2: ${apply(h2, f)}")
            }
        } finally { oracle.close() }
    }
}
