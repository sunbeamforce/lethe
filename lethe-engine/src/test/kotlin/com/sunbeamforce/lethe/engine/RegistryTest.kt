// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.registry.Registry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The generated catalog registry (plan M10 W4): the row counts are those of the real servers it was generated from, and reading it is fast enough. */
class RegistryTest {
    private val expected = mapOf(
        "pg_proc" to listOf(3298, 3331, 3414, 3431), "pg_operator" to listOf(799, 799, 799, 805), "pg_cast" to listOf(229, 229, 235, 249), "pg_aggregate" to listOf(157, 157, 161, 163),
        "pg_type" to listOf(613, 617, 621, 637), "pg_description" to listOf(5172, 5207, 5385, 5408), "pg_opclass" to listOf(177, 177, 177, 179), "pg_amop" to listOf(945, 945, 945, 951),
        "pg_amproc" to listOf(696, 696, 714, 717), "pg_language" to listOf(4, 4, 4, 4), "pg_am" to listOf(7, 7, 7, 7))

    @Test fun rowCountsAreThoseOfTheServers() {
        for ((rel, counts) in expected) for ((i, major) in listOf(16, 17, 18, 19).withIndex()) assertEquals(counts[i], Registry.rows(rel, major).rows.size, "$rel on $major")
    }

    @Test fun aFewKnownRows() {
        val proc = Registry.rows("pg_proc", 17)
        val name = proc.column("proname"); val oid = proc.column("oid")
        assertEquals("177", proc.rows.first { it[name] == "int4pl" }[oid])
        assertEquals("870", proc.rows.first { it[name] == "lower" && it[oid] == "870" }[oid])
        val desc = Registry.rows("pg_description", 17)
        assertTrue(desc.rows.any { it[desc.column("objoid")] == "177" && it[desc.column("description")] == "implementation of + operator" })
    }

    @Test fun readingEveryRelationOfAMajorIsFast() {
        val start = System.nanoTime()
        for (r in Registry.relations()) Registry.rows(r, 19)
        val ms = (System.nanoTime() - start) / 1_000_000
        println("REGISTRY parse of every relation for PostgreSQL 19: $ms ms")
        assertTrue(ms < 3000, "$ms ms")
    }
}
