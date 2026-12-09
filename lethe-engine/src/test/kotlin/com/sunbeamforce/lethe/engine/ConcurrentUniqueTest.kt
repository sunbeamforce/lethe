// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

/** Two sessions that put the same unique key in at the same moment: exactly one may succeed (found by the PetClinic concurrency test; before the fix both did in about half the rounds). */
class ConcurrentUniqueTest {
    @Test fun simultaneousInsertsOfOneKeyAdmitOnlyOne() = race("create table t (id int, k text)", "create unique index u on t (k)", insert = { s, n -> s.execute("insert into t values ($n, 'same')") })

    @Test fun simultaneousUpdatesIntoOneExpressionKeyAdmitOnlyOne() = race("create table t (id int primary key, owner int, k text)", "create unique index u on t (owner, lower(k))",
        prepare = { s, n -> s.execute("insert into t values ($n, null, 'Rex')") }, insert = { s, n -> s.execute("update t set owner = 1 where id = $n") })

    private fun race(create: String, index: String, prepare: (EngineSession, Int) -> Unit = { _, _ -> }, insert: (EngineSession, Int) -> Unit) {
        val engine = Engine()
        engine.connect().also { it.execute(create); it.execute(index) }
        val pool = Executors.newFixedThreadPool(2)
        var bothWon = 0
        try {
            repeat(60) { round ->
                val sessions = listOf(engine.connect(), engine.connect())
                val ids = listOf(round * 2 + 1, round * 2 + 2)
                sessions.forEachIndexed { i, s -> s.execute("begin"); prepare(s, ids[i]) }
                val barrier = CyclicBarrier(2)
                val outcomes = sessions.mapIndexed { i, s -> pool.submit<Boolean> { barrier.await(); try { insert(s, ids[i]); s.execute("commit"); true } catch (e: PgException) { runCatching { s.execute("rollback") }; assertEquals("23505", e.sqlState); false } } }.map { it.get() }
                if (outcomes.all { it }) bothWon++
            }
        } finally { pool.shutdown() }
        assertEquals(0, bothWon, "rounds in which both sessions got the same unique key")
    }
}
