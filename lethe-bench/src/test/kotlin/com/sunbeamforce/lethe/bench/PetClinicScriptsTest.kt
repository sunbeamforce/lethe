// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.SqlTarget
import org.junit.jupiter.api.Test
import java.io.File

/** Scores Spring PetClinic's own Postgres schema+data scripts (a real public app) on each target against the oracle. */
class PetClinicScriptsTest {
    @Test
    fun petclinicScripts() {
        val dir = (File("corpus").takeIf { it.exists() } ?: File("lethe-bench/corpus")).resolve("petclinic")
        val script = dir.resolve("schema-postgres.sql").readText() + ";\n" + dir.resolve("data-postgres.sql").readText()
        val ids = System.getProperty("lethe.targets", "h2-pg-mode,zonky-default").split(",").map { it.trim() }
        Candidates.byId(System.getProperty("lethe.oracle", "testcontainers-default")).use { oracle ->
            oracle.start()
            for (id in ids) Candidates.byId(id).use { tgt ->
                tgt.start()
                val dbs = mutableListOf<BenchDatabase>()
                fun t(c: Candidate) = SqlTarget { c.createDatabase().also { dbs += it }.connect() }
                val r = Differential.diff("petclinic", script, t(oracle), t(tgt))
                println("PETCLINIC $id: ${r.statements} statements, ${r.differences.size} differ")
                r.differences.forEach { println("PETCLINIC   #${it.index} [${it.rule}] ${it.sql}  ||  target: ${it.target.take(130)}") }
                dbs.forEach { runCatching { it.close() } }
            }
        }
    }
}
