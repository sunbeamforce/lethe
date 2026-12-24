// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The `NOT EXISTS` Hash Anti Join EXPLAIN (plan M7c, H3a-narrow): printed where exact, refused by name elsewhere. The exactness itself is checked against a real server by the synthetic corpora `planner-anti-hash-*`. */
class AntiJoinTest {
    private fun session(version: PostgresVersion = PostgresVersion.V16): EngineSession {
        val s = Engine(version = version).connect()
        s.execute("create table o (id int, k int)")
        s.execute("insert into o select g, g % 200 + 40 from generate_series(1, 1500) g")
        s.execute("create table i (id int, ref int)")
        s.execute("insert into i select g, g % 90 from generate_series(1, 900) g")
        s.execute("analyze o"); s.execute("analyze i")
        return s
    }

    private fun plan(s: EngineSession, sql: String) = (s.execute(sql).single() as Result.Rows).rows.map { it[0].toString() }

    private val query = "explain select * from o where not exists (select 1 from i where i.ref = o.k)"

    @Test fun versions16To18PrintTheSamePlan() {
        val plans = listOf(PostgresVersion.V16, PostgresVersion.V17, PostgresVersion.V18).map { plan(session(it), query) }
        assertEquals(plans[0], plans[1])
        assertEquals(plans[0], plans[2])
    }

    @Test fun aPlainNotExistsIsPrintedAsAHashAntiJoin() {
        val lines = plan(session(), query)
        assertTrue(lines.first().startsWith("Hash Anti Join  (cost="), lines.toString())
        assertEquals("  Hash Cond: (o.k = i.ref)", lines[1])
        assertTrue(lines[2].trim().startsWith("->  Seq Scan on o"), lines.toString())
        assertTrue(lines[3].trim().startsWith("->  Hash"), lines.toString())
    }

    @Test fun costsOffPrintsTheShapeOnly() {
        val lines = plan(session(), "explain (costs off) select * from o where not exists (select 1 from i where i.ref = o.k)")
        assertEquals("Hash Anti Join", lines.first())
        assertTrue(lines.none { it.contains("cost=") })
    }

    @Test fun otherVersionsAndShapesAreRefusedByName() {
        for ((sql, what) in listOf(
            query.replace("not exists", "exists") to "EXISTS",
            "$query and id > 5" to "an extra condition",
            "explain select count(*) from o where not exists (select 1 from i where i.ref = o.k)" to "count",
            "explain select * from o where not exists (select 1 from i where i.ref = o.k and i.id > 5)" to "a filter in the subquery",
        )) {
            val e = assertThrows(PgException::class.java, { plan(session(), sql) }, what)
            assertEquals("0A000", e.sqlState, what)
        }
        val e = assertThrows(PgException::class.java) { plan(session(PostgresVersion.V19), query) }
        assertTrue(e.message.orEmpty().contains("under this PostgreSQL version"), e.message)
    }

    @Test fun uniqueInnerKeysNullOuterKeysAndIndexedInnerKeysAreRefused() {
        val unique = session()
        unique.execute("create table u (id int, ref int)")
        unique.execute("insert into u select g, g from generate_series(1, 500) g"); unique.execute("analyze u")
        assertTrue(assertThrows(PgException::class.java) { plan(unique, query.replace("from i ", "from u ").replace("i.ref", "u.ref")) }.message.orEmpty().contains("unique inner key"))
        val nulls = session()
        nulls.execute("update o set k = null where id % 10 = 0"); nulls.execute("analyze o")
        assertTrue(assertThrows(PgException::class.java) { plan(nulls, query) }.message.orEmpty().contains("nulls"))
        val indexed = session()
        indexed.execute("create index i_ref on i (ref)"); indexed.execute("analyze i")
        assertTrue(assertThrows(PgException::class.java) { plan(indexed, query) }.message.orEmpty().contains("index"))
    }

    @Test fun theSwitchTurnsItOff() {
        System.setProperty("lethe.explain.anti", "false")
        try {
            assertThrows(PgException::class.java) { plan(session(), query) }
        } finally {
            System.clearProperty("lethe.explain.anti")
        }
    }
}
