// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * Smoke test only: proves each adapter can start its engine, create a database and answer a query. Timings printed
 * here are informal and are NOT the bake-off (that runs in a separate, controlled harness, WP4).
 * Select candidates with `-Dlethe.candidates=h2-pg-mode,zonky-default` (default: all).
 */
class CandidateSmokeTest {
    private val wanted = System.getProperty("lethe.candidates")?.split(",")?.map { it.trim() }?.toSet()

    @TestFactory
    fun everyCandidateAnswersAQuery(): List<DynamicTest> = Candidates.all()
        .filter { wanted == null || it.id in wanted }
        .map { c ->
            DynamicTest.dynamicTest(c.id) {
                c.use {
                    val t0 = System.nanoTime()
                    c.start()
                    val t1 = System.nanoTime()
                    c.createDatabase().use { db ->
                        val answer = db.connect().use { conn ->
                            conn.createStatement().use { st -> st.executeQuery("select 1").use { rs -> rs.next(); rs.getInt(1) } }
                        }
                        assertEquals(1, answer)
                        val t2 = System.nanoTime()
                        val version = runCatching { db.serverVersion() }.getOrDefault("(no version())")
                        println("SMOKE ${c.id}: start=${(t1 - t0) / 1_000_000} ms, first db+query=${(t2 - t1) / 1_000_000} ms | ${c.describe()} | $version")
                        if (c.id.startsWith("zonky") && System.getProperty("os.arch") == "aarch64") {
                            assertTrue(version.contains("aarch64"), "zonky must run the arm64 Postgres on Apple Silicon, got: $version")
                        }
                    }
                }
            }
        }
}
