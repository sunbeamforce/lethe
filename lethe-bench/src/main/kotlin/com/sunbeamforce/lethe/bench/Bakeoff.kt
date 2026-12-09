// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import com.sunbeamforce.lethe.testkit.Differential
import java.io.File
import java.sql.Connection

/** Median / p95 of a list of millisecond samples. */
data class Stat(val n: Int, val medianMs: Double, val p95Ms: Double) {
    override fun toString() = "n=$n median=${"%.2f".format(medianMs)}ms p95=${"%.2f".format(p95Ms)}ms"
}

object Bakeoff {
    const val WARMUPS = 5
    const val RUNS = 20

    fun stat(samples: List<Double>): Stat {
        val s = samples.sorted()
        return Stat(s.size, s[s.size / 2], s[minOf(s.size - 1, Math.ceil(s.size * 0.95).toInt() - 1)])
    }

    /** Runs [f] [warm] times unrecorded, then [runs] times, returning the elapsed milliseconds of each recorded run. */
    fun time(warm: Int = WARMUPS, runs: Int = RUNS, f: () -> Unit): List<Double> {
        repeat(warm) { f() }
        return List(runs) { val t = System.nanoTime(); f(); (System.nanoTime() - t) / 1e6 }
    }

    /** The public corpus schema every candidate is asked to apply (Spring Batch + Spring Session + Quartz). */
    fun schemaScripts(): List<String> {
        val corpus = listOf(File("corpus"), File("lethe-bench/corpus"), File("../lethe-bench/corpus")).first { it.exists() }
        return listOf("spring-batch/schema-postgresql.sql", "spring-session/schema-postgresql.sql", "quartz/tables_postgres.sql")
            .flatMap { Differential.split(File(corpus, it).readText()) }
    }

    fun applySchema(conn: Connection) {
        val st = conn.createStatement()
        for (s in schemaScripts()) st.execute(s)
        st.close()
    }

    private val tables = listOf("batch_step_execution_context", "batch_job_execution_context", "batch_job_execution_params", "batch_step_execution",
        "batch_job_execution", "batch_job_instance")

    private fun dirty(conn: Connection) {
        conn.createStatement().use { st ->
            for (i in 1..100) st.execute("insert into batch_job_instance (job_instance_id, version, job_name, job_key) values ($i, 0, 'j$i', 'k$i')")
        }
    }

    private fun truncateAll(conn: Connection, h2: Boolean) {
        conn.createStatement().use { st ->
            if (h2) { st.execute("set referential_integrity false"); tables.forEach { st.execute("truncate table $it") }; st.execute("set referential_integrity true") }
            else st.execute("truncate table ${tables.joinToString(",")}")
        }
    }

    /** All warm-JVM operations for one candidate; returns name -> samples. */
    fun warmOps(c: Candidate): LinkedHashMap<String, Stat> {
        val out = LinkedHashMap<String, Stat>()
        val multi = c.id != "pglite4j" // pglite4j is one JVM-wide instance: no independent databases
        if (multi) {
            out["empty database + first query"] = stat(time { c.createDatabase().use { db -> db.connect().use { it.createStatement().execute("select 1") } } })
            out["apply public schemas (3 scripts, 61 statements)"] = stat(time { c.createDatabase().use { db -> db.connect().use { applySchema(it) } } })
            if (c.supportsTemplates) {
                val tmpl = c.createDatabase().also { db -> db.connect().use { applySchema(it) } }
                out["migrated clone + first query (template)"] = stat(time { c.createDatabaseFromTemplate(tmpl).use { db -> db.connect().use { it.createStatement().execute("select count(*) from batch_job_instance") } } })
                tmpl.close()
            }
        } else {
            val db = c.createDatabase()
            out["apply public schemas (once; single instance)"] = stat(listOf(db.connect().use { val t = System.nanoTime(); applySchema(it); (System.nanoTime() - t) / 1e6 }))
        }
        // reset between tests, on one migrated database
        val db = if (multi) c.createDatabase().also { d -> d.connect().use { applySchema(it) } } else c.createDatabase()
        val h2 = db.jdbcUrl.startsWith("jdbc:h2")
        db.connect().use { conn ->
            conn.autoCommit = false
            repeat(WARMUPS) { dirty(conn); conn.rollback() }
            out["reset: rollback after 100 inserts (reset step only)"] = stat(List(RUNS) { dirty(conn); val t = System.nanoTime(); conn.rollback(); (System.nanoTime() - t) / 1e6 })
            conn.autoCommit = true
            out["reset: truncate all batch tables after 100 inserts (reset step only)"] = stat(List(RUNS) { dirty(conn); val t = System.nanoTime(); truncateAll(conn, h2); (System.nanoTime() - t) / 1e6 })
        }
        if (multi) db.close()
        return out
    }
}

/** `java -cp ... com.sunbeamforce.lethe.bench.BakeoffMainKt <candidate-id> <cold|ops>`; prints `RESULT` lines. */
fun main(args: Array<String>) {
    val c = Candidates.byId(args[0])
    when (args[1]) {
        "cold" -> {
            val t0 = System.nanoTime()
            c.start()
            val t1 = System.nanoTime()
            c.createDatabase().use { db -> db.connect().use { it.createStatement().executeQuery("select 1").use { rs -> rs.next() } } }
            val t2 = System.nanoTime()
            println("RESULT cold ${c.id} start_ms=${(t1 - t0) / 1_000_000} first_query_ms=${(t2 - t1) / 1_000_000} total_ms=${(t2 - t0) / 1_000_000}")
            c.close()
        }
        "ops" -> {
            c.use { it.start(); Bakeoff.warmOps(it).forEach { (k, v) -> println("RESULT ops ${c.id} | $k | $v") } }
        }
        "mem" -> c.use { it.start(); Bakeoff2.memory(it) }
        "fork" -> c.use { Bakeoff2.fork(it) }
        "conc" -> c.use { it.start(); Bakeoff2.concurrency(it) }
        else -> error("mode must be cold, ops, mem, fork or conc")
    }
    System.exit(0)
}
