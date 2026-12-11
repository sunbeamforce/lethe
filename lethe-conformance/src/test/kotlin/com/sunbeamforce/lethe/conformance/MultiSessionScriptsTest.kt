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
            // A script whose traces differ is run again, up to twice: scripts that depend on deadlock timeouts of 50 ms can differ on a loaded 2-CPU runner and then agree on the
            // rerun. A divergence that repeats is real and fails; one that disappears is printed as FLAKY so it stays visible.
            var o: List<String> = emptyList(); var l: List<String> = emptyList(); var attempt = 0
            do {
                val dbs = ArrayList<BenchDatabase>()
                try {
                    o = try { MultiSessionRunner({ dbs.last().connect() }, 5_000).let { r -> dbs += oracle.createDatabase(); r.run(script) } } catch (e: Throwable) { listOf("ORACLE RUNNER FAILED: ${e.message?.take(200)}") }
                    l = try { MultiSessionRunner({ dbs.last().connect() }, 5_000).let { r -> dbs += lethe.createDatabase(); r.run(script) } } catch (e: Throwable) { listOf("LETHE RUNNER FAILED: ${e.message?.take(200)}") }
                } finally { dbs.forEach { runCatching { it.close() } } }
                attempt++
            } while (o != l && attempt < 3)
            count++
            if (o != l) mismatches += "${script.name}\n   oracle: $o\n   lethe:  $l"
            else { println("SCRIPT ${script.name}: same (${o.size} events)" + if (attempt > 1) " FLAKY: differed on ${attempt - 1} earlier run(s)" else ""); if (System.getProperty("lethe.scripts.show") != null) o.forEach { println("   TRACE $it") } }
        }
        println("SCRIPT $count scripts, ${mismatches.size} differ")
        mismatches.forEach { println("SCRIPTDIFF $it") }
        assertEquals(emptyList<String>(), mismatches)
    }
}
