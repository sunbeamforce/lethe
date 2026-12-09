// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

/** Runs the bake-off operations against Lethe and H2 in the same JVM session: `-Dlethe.bench=1`. Prints RESULT lines (indicative; see docs/compat/bakeoff-method.md). */
@EnabledIfSystemProperty(named = "lethe.bench", matches = ".+")
class LetheBenchTest {
    @Test fun coldAndOps() {
        for (id in listOf("lethe", "h2-pg-mode")) {
            val c = Candidates.byId(id)
            val t0 = System.nanoTime(); c.start(); val t1 = System.nanoTime()
            c.createDatabase().use { db -> db.connect().use { it.createStatement().executeQuery("select 1").use { rs -> rs.next() } } }
            val t2 = System.nanoTime()
            println("RESULT cold $id start_ms=${(t1 - t0) / 1_000_000} first_query_ms=${(t2 - t1) / 1_000_000} total_ms=${(t2 - t0) / 1_000_000}")
            Bakeoff.warmOps(c).forEach { (k, v) -> println("RESULT ops $id | $k | $v") }
            c.close()
        }
    }

    @Test fun memory() {
        for (id in listOf("lethe", "h2-pg-mode")) { val c = Candidates.byId(id); c.start(); Bakeoff2.memory(c); c.close() }
    }
}
