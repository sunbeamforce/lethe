// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import com.sunbeamforce.lethe.testkit.CaseReport
import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.SqlTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Runs every synthetic feature script on the real-Postgres oracle and on each target, scoring divergence per ADR 0005.
 * `-Dlethe.oracle=<id>` (default testcontainers-default), `-Dlethe.targets=a,b` (default h2-pg-mode).
 * Writes `target/synthetic-<target>.md`.
 */
class SyntheticFeaturesTest {
    private val corpus = (File("corpus").takeIf { it.exists() } ?: File("lethe-bench/corpus")).resolve("synthetic")
    private val cases = corpus.listFiles { f -> f.extension == "sql" }!!.sortedBy { it.name }

    private fun runAll(oracle: Candidate, target: Candidate): List<CaseReport> = cases.map { f ->
        val dbs = mutableListOf<BenchDatabase>()
        fun t(c: Candidate) = object : SqlTarget {
            var db: BenchDatabase? = null
            override fun connect() = c.createDatabase().also { dbs += it; db = it }.connect()
            override fun connectAs(role: String) = db!!.connectAs(role)
        }
        try { Differential.diff(f.nameWithoutExtension, f.readText(), t(oracle), t(target)) }
        catch (e: Exception) { CaseReport(f.nameWithoutExtension, 0, listOf(com.sunbeamforce.lethe.testkit.Difference(0, "(harness)", "harness error", "", e.toString().take(200)))) }
        finally { dbs.forEach { runCatching { it.close() } } }
    }

    private fun write(target: String, reports: List<CaseReport>) {
        val out = File("target").also { it.mkdirs() }.resolve("synthetic-$target.md")
        val bad = reports.count { it.diverges }
        out.writeText(buildString {
            appendLine("# Synthetic features: $target vs oracle ($bad of ${reports.size} cases diverge)\n")
            val byRule = reports.flatMap { it.differences }.groupingBy { it.rule.substringBefore(':') }.eachCount().toSortedMap()
            val casesByRule = byRule.keys.associateWith { k -> reports.count { r -> r.differences.any { it.rule.startsWith("$k:") } } }
            appendLine("Statements by ADR 0005 rule: " + byRule.entries.joinToString { "rule ${it.key}: ${it.value} statements in ${casesByRule[it.key]} cases" } + "\n")
            reports.forEach { r ->
                appendLine("## ${r.name}: ${if (r.diverges) "DIVERGES (${r.differences.size} of ${r.statements} statements)" else "same"}")
                r.differences.forEach { d -> appendLine("- stmt ${d.index} `${d.sql}` [${d.rule}]\n  - oracle: ${d.oracle}\n  - target: ${d.target}") }
            }
        })
        println("SYNTHETIC $target: $bad of ${reports.size} cases diverge -> ${out.path}")
        println("SYNTHETIC   by rule: " + reports.flatMap { it.differences }.groupingBy { it.rule }.eachCount().toSortedMap())
        val onlyRule3 = reports.filter { r -> r.diverges && r.differences.all { it.rule.startsWith("3:") } }.map { it.name }
        println("SYNTHETIC   cases diverging ONLY by error class (rule 3): $onlyRule3")
        reports.filter { it.diverges }.forEach { println("SYNTHETIC   ${it.name}: ${it.differences.size} diff(s), first: [${it.differences.first().rule}] ${it.differences.first().sql}") }
    }

    @Test
    fun oracleAgainstItselfShowsNoDifferences() {
        val a = Candidates.byId(System.getProperty("lethe.oracle", "testcontainers-default"))
        a.use { it.start(); val reports = runAll(it, it); write("self", reports)
            assertEquals(emptyList<String>(), reports.filter { r -> r.diverges }.map { r -> r.name }, "the harness must be deterministic: oracle vs itself") }
    }

    /** Lists every statement that ERRORS on the oracle, so unintended script bugs can be told from intended errors. */
    @Test
    fun dumpOracleErrors() {
        Candidates.byId(System.getProperty("lethe.oracle", "testcontainers-default")).use { o ->
            o.start()
            for (f in cases) {
                val db = o.createDatabase()
                try {
                    Differential.execute(object : SqlTarget { override fun connect() = db.connect(); override fun connectAs(role: String) = db.connectAs(role) }, f.readText()).forEach { r ->
                        val e = r.outcome as? com.sunbeamforce.lethe.testkit.Outcome.Error
                        if (e != null) println("ORACLE-ERR ${f.nameWithoutExtension} #${r.index} [${e.sqlState}] ${e.message.take(90)} <= ${r.sql.lineSequence().first().take(70)}")
                    }
                } finally { db.close() }
            }
        }
    }

    @Test
    fun targetsAgainstOracle() {
        val ids = System.getProperty("lethe.targets", "h2-pg-mode").split(",").map { it.trim() }
        Candidates.byId(System.getProperty("lethe.oracle", "testcontainers-default")).use { oracle ->
            oracle.start()
            for (id in ids) Candidates.byId(id).use { tgt -> tgt.start(); write(id, runAll(oracle, tgt)) }
        }
    }
}
