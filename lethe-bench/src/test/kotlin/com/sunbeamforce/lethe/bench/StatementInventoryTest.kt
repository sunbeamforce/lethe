// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.Outcome
import com.sunbeamforce.lethe.testkit.SqlTarget
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Writes `target/statements.tsv`: every corpus statement with the real-Postgres oracle's verdict on its SYNTAX (valid unless
 * the server answers SQLSTATE 42601). Input for the parser spike (working plan M0-foundations (not in this repository), WP6) and the gap catalogue (WP7).
 * Columns: group, file, index, syntaxValid(1/0), oracleState, sql (tabs and newlines escaped).
 */
class StatementInventoryTest {
    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "").replace("\n", "\\n")

    @Test
    fun writeInventory() {
        val corpus = File("corpus").takeIf { it.exists() } ?: File("lethe-bench/corpus")
        val files = corpus.walkTopDown().filter { it.isFile && it.extension == "sql" }
            .filter { !it.name.contains("drop") && !it.name.contains("migration") }.sortedBy { it.path }.toList()
        val rows = mutableListOf<String>()
        Candidates.byId(System.getProperty("lethe.oracle", "testcontainers-default")).use { oracle ->
            oracle.start()
            for (f in files) {
                val group = f.relativeTo(corpus).path.substringBefore('/')
                val db = oracle.createDatabase()
                try {
                    // Spring/Quartz/PetClinic/synthetic scripts run in order in one fresh database; negatives run statement by statement.
                    Differential.execute(object : SqlTarget { override fun connect() = db.connect(); override fun connectAs(role: String) = db.connectAs(role) }, f.readText()).forEach { r ->
                        val state = (r.outcome as? Outcome.Error)?.sqlState ?: "ok"
                        rows += listOf(group, f.name, r.index, if (state == "42601") 0 else 1, state, esc(r.sql)).joinToString("\t")
                    }
                } finally { runCatching { db.close() } }
            }
        }
        File("target").mkdirs(); File("target/statements.tsv").writeText(rows.joinToString("\n") + "\n")
        val byGroup = rows.groupBy { it.substringBefore('\t') }.mapValues { it.value.size }
        println("INVENTORY ${rows.size} statements, valid=${rows.count { it.split('\t')[3] == "1" }}, invalid=${rows.count { it.split('\t')[3] == "0" }}, by group=$byGroup")
    }
}
