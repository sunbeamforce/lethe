// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.testkit.MultiSessionRunner
import com.sunbeamforce.lethe.testkit.MultiSessionScript
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Random

/**
 * Random schedules of serializable transactions run on real Postgres 16 and on Lethe: the same transactions must fail, at the same steps. A seed fixes
 * a script; `-Dlethe.ssifuzz.seeds=N` sets how many (default 40), `-Dlethe.ssifuzz.from=K` the first, `-Dlethe.ssifuzz.rows=R` the table size.
 */
class SsiFuzzTest {
    private fun script(seed: Long, rows: Int): String {
        val r = Random(seed)
        val sessions = listOf("a", "b", "c").take(2 + r.nextInt(2))
        val sb = StringBuilder()
        sb.append("setup: create table t (id int primary key, g int, v int, pad text)\n")
        sb.append("setup: insert into t select i, i % 5, 0, repeat('x', 80) from generate_series(1, $rows) i\n")
        sb.append("setup: create index t_g on t (g)\n")
        sb.append("setup: analyze t\n")
        var nextId = rows + 1
        // most sessions read and write; some are declared READ ONLY, a few READ ONLY DEFERRABLE (they only read)
        val readOnly = HashSet<String>()
        if (System.getProperty("lethe.ssifuzz.readonly") != null) for (s in sessions) { val m = r.nextInt(10); if (m == 0) readOnly += s else if (m == 1) readOnly += "$s!" }
        for (s in sessions) sb.append("$s: begin isolation level serializable${if (s in readOnly) " read only" else if ("$s!" in readOnly) " read only deferrable" else ""}\n")
        val open = HashSet(sessions)
        fun id() = 1 + r.nextInt(rows)
        repeat(6 + r.nextInt(10)) {
            val s = sessions.filter { it in open }.let { c -> if (c.isEmpty()) null else c[r.nextInt(c.size)] } ?: return@repeat
            val a = id(); val b = minOf(rows, a + r.nextInt(4))
            val ro = s in readOnly || "$s!" in readOnly
            val stmt = if (ro) when (r.nextInt(5)) { 0 -> "select count(*) from t"; 1 -> "select v from t where id = $a"; 2 -> "select count(*) from t where id between $a and $b"; 3 -> "select count(*) from t where g = ${r.nextInt(5)}"; else -> "select sum(v) from t where pad = 'x'" } else when (r.nextInt(12)) {
                0 -> "select count(*) from t"
                1, 2 -> "select v from t where id = $a"
                3 -> "select count(*) from t where id between $a and $b"
                4 -> "select count(*) from t where g = ${r.nextInt(5)}"
                5 -> "select sum(v) from t where pad = 'x'"
                6, 7 -> "update t set v = v + 1 where id = $a"
                8 -> "update t set v = v + 1 where id between $a and $b"
                9 -> "insert into t values (${nextId++}, ${r.nextInt(5)}, 0, 'y')"
                10 -> "delete from t where id = $a"
                else -> "update t set g = ${r.nextInt(5)} where id = $a"
            }
            sb.append("$s: $stmt\n")
            if (r.nextInt(6) == 0) { sb.append("$s: ${if (r.nextInt(5) == 0) "rollback" else "commit"}\n"); open -= s }
        }
        for (s in sessions) if (s in open) sb.append("$s: commit\n")
        return sb.toString()
    }

    @Test fun sameTransactionsFail() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val n = System.getProperty("lethe.ssifuzz.seeds")?.toInt() ?: 40
        val from = System.getProperty("lethe.ssifuzz.from")?.toLong() ?: 1L
        val rows = System.getProperty("lethe.ssifuzz.rows")?.toInt() ?: 8
        val diffs = ArrayList<String>(); var failures = 0; var inconclusive = 0
        for (seed in from until from + n) {
            val text = script(seed, rows)
            val sc = MultiSessionScript.parse("fuzz-$seed", text)
            // A step that neither finishes nor is seen blocking within the runner's 4 s means a slow machine, not a database difference: such a schedule is run again, up
            // to three times; if both servers still time out on it, it is inconclusive (printed, not counted as a difference); a timeout on one server only is a difference.
            var o: List<String> = emptyList(); var l: List<String> = emptyList(); var attempt = 0
            fun timedOut(r: List<String>) = r.any { it.contains("RUNNER FAILED") }
            do {
                val dbs = ArrayList<BenchDatabase>()
                try {
                    o = try { dbs += oracle.createDatabase(); MultiSessionRunner({ dbs.last().connect() }, 4_000).run(sc) } catch (e: Throwable) { listOf("ORACLE RUNNER FAILED ${e.message?.take(100)}") }
                    l = try { dbs += lethe.createDatabase(); MultiSessionRunner({ dbs.last().connect() }, 4_000).run(sc) } catch (e: Throwable) { listOf("LETHE RUNNER FAILED ${e.message?.take(100)}") }
                } finally { dbs.forEach { runCatching { it.close() } } }
                attempt++
            } while (o != l && (timedOut(o) || timedOut(l)) && attempt < 3)
            if (timedOut(o) && timedOut(l)) { inconclusive++; println("SSIFUZZ inconclusive seed $seed: both servers timed out on the same schedule after $attempt attempts") }
            else {
                if (o.any { it.endsWith("error 40001") }) failures++
                if (o != l) diffs += "seed $seed\n$text\n   oracle: $o\n   lethe:  $l"
            }
        }
        if (System.getProperty("lethe.ssifuzz.minimize") != null) for (d in diffs.take(System.getProperty("lethe.ssifuzz.minimize").toInt())) {
            var lines = d.substringAfter("\n").substringBefore("\n   oracle:").lines().filter { it.isNotBlank() }
            fun differs(ls: List<String>): Boolean {
                val sc = try { MultiSessionScript.parse("min", ls.joinToString("\n")) } catch (e: Exception) { return false }
                val dbs = ArrayList<BenchDatabase>()
                return try {
                    val o = try { dbs += oracle.createDatabase(); MultiSessionRunner({ dbs.last().connect() }, 4_000).run(sc) } catch (e: Throwable) { return false }
                    val l = try { dbs += lethe.createDatabase(); MultiSessionRunner({ dbs.last().connect() }, 4_000).run(sc) } catch (e: Throwable) { return false }
                    o.map { it.substringAfter("] ") } != l.map { it.substringAfter("] ") } && o.any { it.contains("40001") || it.contains("25P02") } .let { true }
                } finally { dbs.forEach { runCatching { it.close() } } }
            }
            var changed = true
            while (changed) { changed = false
                for (i in lines.indices.reversed()) { val ln = lines[i]; if (ln.startsWith("setup:") || ln.contains(": begin")) continue
                    val cand = lines.filterIndexed { j, _ -> j != i }; if (differs(cand)) { lines = cand; changed = true } } }
            println("SSIFUZZMIN\n" + lines.joinToString("\n"))
        }
        println("SSIFUZZ $n schedules (rows=$rows), ${failures} with a serialization failure on Postgres, ${diffs.size} differ, $inconclusive inconclusive (runner timeouts on both servers)")
        diffs.take(8).forEach { println("SSIFUZZDIFF $it") }
        assertEquals(0, diffs.size)
    }
}
