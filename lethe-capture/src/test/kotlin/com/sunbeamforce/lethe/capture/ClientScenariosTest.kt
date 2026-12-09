// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Runs every real-client scenario against the oracle (must all pass, otherwise the scenario is broken) and against the
 * chosen targets. `-Dlethe.targets=h2-pg-mode,zonky-default` (default h2-pg-mode). Writes `target/client-scenarios.md`.
 */
class ClientScenariosTest {
    private fun root(e: Throwable): String { var c: Throwable = e; while (c.cause != null && c.cause !== c) c = c.cause!!; return (c.javaClass.simpleName + ": " + (c.message ?: "").lineSequence().first().take(130)) }

    private fun runOn(id: String): Map<String, Pair<Boolean, String>> {
        val cand = Candidates.byId(id)
        return cand.use { c ->
            c.start()
            scenarios.associate { s ->
                val db = c.createDatabase()
                val res = try { true to s.run(db) } catch (e: Throwable) { false to root(e) } finally { runCatching { db.close() } }
                "${s.client}/${s.name}" to res
            }
        }
    }

    @Test
    fun clientsAgainstOracleAndTargets() {
        val oracleId = System.getProperty("lethe.oracle", "testcontainers-default")
        val targets = System.getProperty("lethe.targets", "h2-pg-mode").split(",").map { it.trim() }
        val oracle = runOn(oracleId)
        val results = targets.associateWith { runOn(it) }
        val md = buildString {
            appendLine("# Real-client scenarios (oracle: $oracleId)\n")
            appendLine("| Scenario | oracle | " + targets.joinToString(" | ") + " |"); appendLine("|---|---|" + targets.joinToString("") { "---|" })
            oracle.keys.forEach { k -> appendLine("| $k | ${if (oracle[k]!!.first) "ok" else "FAIL"} | " + targets.joinToString(" | ") { t -> results[t]!![k]!!.let { if (it.first) "ok" else "FAIL" } } + " |") }
            appendLine()
            targets.forEach { t -> oracle.keys.filter { !results[t]!![it]!!.first }.forEach { k -> appendLine("- **$t** `$k`: ${results[t]!![k]!!.second}") } }
            oracle.filter { !it.value.first }.forEach { (k, v) -> appendLine("- **ORACLE FAILS** `$k`: ${v.second}") }
        }
        File("target").mkdirs(); File("target/client-scenarios.md").writeText(md)
        md.lines().filter { it.startsWith("|") || it.startsWith("- ") }.forEach { println("CLIENT $it") }
        assertEquals(emptyList<String>(), oracle.filter { !it.value.first }.keys.toList(), "scenarios must pass on the real-Postgres oracle")
    }
}
