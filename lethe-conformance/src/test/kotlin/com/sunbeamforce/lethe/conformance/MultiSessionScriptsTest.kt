// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.testkit.MultiSessionRunner
import com.sunbeamforce.lethe.testkit.MultiSessionScript
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/** Every `*.mscript` under test resources runs on real Postgres 16 and on Lethe; the traces (results, which steps block, when they unblock) must be identical. */
class MultiSessionScriptsTest {
    private val dir = File(MultiSessionScriptsTest::class.java.getResource("/scripts")!!.toURI())

    @Test fun scriptsAgreeWithPostgres() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val mismatches = ArrayList<String>(); var count = 0
        val only = System.getProperty("lethe.scripts")
        for (f in dir.listFiles { x -> x.extension == "mscript" && (only == null || x.name.contains(only)) }!!.sortedBy { it.name }) {
            val script = MultiSessionScript.parse(f.nameWithoutExtension, f.readText())
            val dbs = ArrayList<BenchDatabase>()
            try {
                val o = try { MultiSessionRunner({ dbs.last().connect() }, 5_000).let { r -> dbs += oracle.createDatabase(); r.run(script) } } catch (e: Throwable) { listOf("ORACLE RUNNER FAILED: ${e.message?.take(200)}") }
                val l = try { MultiSessionRunner({ dbs.last().connect() }, 5_000).let { r -> dbs += lethe.createDatabase(); r.run(script) } } catch (e: Throwable) { listOf("LETHE RUNNER FAILED: ${e.message?.take(200)}") }
                count++
                if (o != l) mismatches += "${script.name}\n   oracle: $o\n   lethe:  $l" else { println("SCRIPT ${script.name}: same (${o.size} events)"); if (System.getProperty("lethe.scripts.show") != null) o.forEach { println("   TRACE $it") } }
            } finally { dbs.forEach { runCatching { it.close() } } }
        }
        println("SCRIPT $count scripts, ${mismatches.size} differ")
        mismatches.forEach { println("SCRIPTDIFF $it") }
        assertEquals(emptyList<String>(), mismatches)
    }
}
