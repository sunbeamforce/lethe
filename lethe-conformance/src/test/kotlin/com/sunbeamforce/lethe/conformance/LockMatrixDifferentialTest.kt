// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.testkit.MultiSessionRunner
import com.sunbeamforce.lethe.testkit.MultiSessionScript
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The row-lock conflict table, generated rather than hand-picked: every ordered pair of (a row operation held by session a in an open transaction) and
 * (an operation by session b), with a then committing and, separately, rolling back. Operations: the four SELECT ... FOR strengths, a non-key UPDATE,
 * a key UPDATE and a DELETE; session b also tries NOWAIT and SKIP LOCKED variants and a plain SELECT. Run on Postgres 16 and Lethe; traces must be identical.
 * A second family covers the foreign-key locks (child insert and child key update against parent operations).
 */
class LockMatrixDifferentialTest {
    private val setup = listOf("setup: create table t (id int primary key, v int)", "setup: insert into t values (1, 0), (2, 0)")
    private val heldByA = linkedMapOf(
        "for-key-share" to "select * from t where id = 1 for key share", "for-share" to "select * from t where id = 1 for share",
        "for-no-key-update" to "select * from t where id = 1 for no key update", "for-update" to "select * from t where id = 1 for update",
        "update-nonkey" to "update t set v = v + 1 where id = 1", "update-key" to "update t set id = 10 where id = 1", "delete" to "delete from t where id = 1")
    private val triedByB: Map<String, String> = LinkedHashMap(heldByA).also { m ->
        m["plain-select"] = "select * from t where id = 1"
        for ((n, mode) in listOf("key-share" to "for key share", "share" to "for share", "no-key-update" to "for no key update", "update" to "for update")) {
            m["for-$n-nowait"] = "select * from t where id = 1 $mode nowait"; m["for-$n-skip"] = "select * from t where id = 1 $mode skip locked"
        }
    }

    private fun scripts(): List<MultiSessionScript> {
        val out = ArrayList<MultiSessionScript>()
        for ((an, a) in heldByA) for ((bn, b) in triedByB) for (end in listOf("commit", "rollback")) {
            val text = (setup + listOf("a: begin", "a: $a", "b: $b", "a: $end", "b: select id, v from t order by id")).joinToString("\n")
            out += MultiSessionScript.parse("rowlock-$an-then-$bn-$end", text)
        }
        // foreign keys: the child insert needs FOR KEY SHARE on the parent row, so only key changes and deletes of the parent conflict with it
        val fkSetup = listOf("setup: create table p (id int primary key, n int)", "setup: create table c (id int primary key, pid int references p(id))", "setup: insert into p values (1, 0), (2, 0)", "setup: insert into c values (1, 2)")
        val parentOps = linkedMapOf("update-nonkey" to "update p set n = n + 1 where id = 1", "update-key" to "update p set id = 10 where id = 1", "delete" to "delete from p where id = 1",
            "for-update" to "select * from p where id = 1 for update", "for-no-key-update" to "select * from p where id = 1 for no key update", "for-share" to "select * from p where id = 1 for share")
        val childOps = linkedMapOf("insert-child" to "insert into c values (5, 1)", "update-child-fk" to "update c set pid = 1 where id = 1", "update-child-nonfk" to "update c set id = id where id = 1")
        for ((pn, p) in parentOps) for ((cn, c) in childOps) for (end in listOf("commit", "rollback"))
            out += MultiSessionScript.parse("fk-$pn-then-$cn-$end", (fkSetup + listOf("a: begin", "a: $p", "b: $c", "a: $end", "b: select id, pid from c order by id")).joinToString("\n"))
        for ((cn, c) in childOps) for ((pn, p) in parentOps) for (end in listOf("commit", "rollback"))
            out += MultiSessionScript.parse("fk-$cn-then-$pn-$end", (fkSetup + listOf("a: begin", "a: $c", "b: $p", "a: $end", "b: select id, n from p order by id")).joinToString("\n"))
        return out
    }

    @Test fun matrixAgreesWithPostgres() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val all = scripts()
        val diffs = ArrayList<String>()
        for (s in all) {
            val dbs = ArrayList<BenchDatabase>()
            try {
                val o = oracle.createDatabase().also { dbs += it }.let { d -> MultiSessionRunner({ d.connect() }).run(s) }
                val l = lethe.createDatabase().also { dbs += it }.let { d -> try { MultiSessionRunner({ d.connect() }).run(s) } catch (e: Throwable) { listOf("RUNNER FAILED: ${e.message?.take(150)}") } }
                if (o != l) diffs += "${s.name}\n   oracle: $o\n   lethe:  $l"
            } finally { dbs.forEach { runCatching { it.close() } } }
        }
        println("LOCKMATRIX ${all.size} scripts, ${diffs.size} differ")
        diffs.take(int(System.getProperty("lethe.matrix.show", "12"))).forEach { println("LOCKDIFF $it") }
        assertEquals(emptyList<String>(), diffs.map { it.lineSequence().first() })
    }

    private fun int(s: String) = s.toInt()
}
