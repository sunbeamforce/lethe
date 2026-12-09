// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.server.RecordedStatement
import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.JsonReader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Replays a recording made with `-Dlethe.record=<file>` (an unmodified application suite run on Lethe) on real PostgreSQL and compares every outcome (the shadow
 * run of Gate G2). Each recorded server gets a fresh oracle database and one oracle connection per recorded connection, so session state matches.
 * Usage: `mvn test -pl lethe-capture -Dtest=ReplayRecordingTest -DargLine="-Dlethe.replay.file=<file> [-Dlethe.replay.report=<file>]"`.
 */
class ReplayRecordingTest {
    private fun strings(j: Json?): List<String?> = j?.items?.map { (it as? Json.Str)?.value } ?: emptyList()

    /** A recorded statement, or (when [statement] is null) a `mark` or `reset` event of the server. */
    private class Entry(val server: Int, val database: String, val event: String?, val statement: RecordedStatement?)

    private fun read(file: File): List<Entry> = file.useLines { lines ->
        lines.filter { it.isNotBlank() }.map { line ->
            val j = JsonReader.parse(line)
            if (j["event"] != null) return@map Entry((j["server"] as Json.Num).int, j["database"]?.str ?: "", j["event"]!!.str, null)
            val rows = (j["rows"] as? Json.Arr)?.elements?.map { strings(it) }
            Entry((j["server"] as Json.Num).int, j["database"]!!.str!!, null, RecordedStatement(j["database"]!!.str!!, (j["connection"] as Json.Num).int, j["sql"]!!.str!!, strings(j["params"]), strings(j["columns"]).map { it!! }, rows, j["tag"]?.str, j["sqlState"]?.str, j["paramTypes"]?.items?.map { (it as Json.Num).int } ?: emptyList()))
        }.toList()
    }

    @Test fun replay() {
        val path = System.getProperty("lethe.replay.file"); assumeTrue(path != null, "no -Dlethe.replay.file given")
        val events = read(File(path!!))
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        oracle.createDatabase().use { d -> d.connect().use { c -> c.createStatement().use { st -> runCatching { st.execute("create role lethe superuser login") } } } }
        val diffs = ArrayList<String>(); var replayed = 0
        for ((server, group) in events.groupBy { it.server to it.database }) {
            var odb = oracle.createDatabase()
            var conns = HashMap<Int, java.sql.Connection>()
            var runners = HashMap<Int, java.util.concurrent.ExecutorService>()      // one thread per connection: a statement that waits for another session's lock must not stop the replay of the others
            val pending = ArrayList<Pair<RecordedStatement, java.util.concurrent.Future<RecordedStatement>>>()
            val prefix = ArrayList<RecordedStatement>()          // everything before the last `mark`: replayed again, silently, when the data is reset
            var sinceMark = ArrayList<RecordedStatement>()
            fun connFor(ev: RecordedStatement) = conns.getOrPut(ev.connection) { odb.connect().also { it.autoCommit = true; it.createStatement().use { st -> st.execute("set time zone 'UTC'") } } }       // Lethe sessions start in UTC
            fun runnerFor(ev: RecordedStatement) = runners.getOrPut(ev.connection) { java.util.concurrent.Executors.newSingleThreadExecutor() }
            fun settle() {
                for ((ev, f) in pending) {
                    val got = try { f.get(60, java.util.concurrent.TimeUnit.SECONDS) } catch (e: Exception) { ev.copy(rows = null, tag = null, sqlState = "HANG") }
                    replayed++
                    val skip = ShadowCompare.volatile.any { it.containsMatchIn(ev.sql) }
                    val a = if (skip) ShadowCompare.coarse(ev) else ShadowCompare.comparable(ev)
                    val b = if (skip) ShadowCompare.coarse(got) else ShadowCompare.comparable(got)
                    if (a != b) diffs += "server $server: ${ev.sql.take(160).replace('\n', ' ')} | params=${ev.params.take(4)} | lethe=${a.take(200)} | postgres=${b.take(200)}"
                }
                pending.clear()
            }
            fun closeAll() { runners.values.forEach { it.shutdownNow() }; conns.values.forEach { runCatching { it.close() } }; runCatching { odb.close() } }
            try {
                for (e in group) {
                    when (e.event) {
                        "mark" -> { settle(); prefix += sinceMark; sinceMark = ArrayList() }
                        "reset" -> {
                            settle(); closeAll()
                            odb = oracle.createDatabase(); conns = HashMap(); runners = HashMap()
                            for (p in prefix) ShadowCompare.replay(connFor(p), p)
                            sinceMark = ArrayList()
                        }
                        else -> {
                            val ev = e.statement!!; sinceMark += ev
                            val conn = connFor(ev)
                            val f = runnerFor(ev).submit<RecordedStatement> { ShadowCompare.replay(conn, ev) }
                            pending += ev to f
                            // wait briefly: a statement that finishes is settled before the next one starts, so the order of the recording is kept; one that blocks is left running
                            try { f.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.TimeoutException) {}
                        }
                    }
                }
                settle()
            } finally { closeAll() }
        }
        System.getProperty("lethe.replay.report")?.let { File(it).writeText(diffs.joinToString("\n")) }
        println("REPLAY ${events.count { it.statement != null }} recorded statements from ${events.map { it.server }.distinct().size} servers, replayed $replayed, ${diffs.size} differ")
        diffs.take(40).forEach { println("REPLAYDIFF $it") }
        assertEquals(emptyList<String>(), diffs, "recorded statements whose outcome differs between Lethe and PostgreSQL")
    }
}
