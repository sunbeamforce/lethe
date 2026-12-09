// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.bench.BenchDatabase
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.sql.DriverManager

/**
 * Runs every real-client scenario against REAL Postgres 16 with `log_statement=all` and records the SQL that the
 * clients (pgjdbc, Hibernate, Flyway, Liquibase) actually send. Output: `target/traffic-capture.tsv` with columns
 * client, scenario, protocol (simple/extended), sql (escaped). Input for M1.6 (catalog queries) and the gap catalogue.
 * Opt-in: `-Dlethe.capture=true`, because it starts a container.
 */
class TrafficCaptureTest {
    private val entry = Regex("""^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d+ \S+)\|([^|]*)\|(\d+)\|(\w+):  (.*)$""")
    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "").replace("\n", "\\n")

    /** Parses the server log into (database, protocol, sql) tuples. */
    private fun parse(log: String): List<Triple<String, String, String>> {
        val out = mutableListOf<Triple<String, String, String>>()
        var cur: Pair<String, StringBuilder>? = null; var db = ""; var proto = ""
        fun flush() { cur?.let { (_, b) -> out += Triple(db, proto, b.toString().trim()) }; cur = null }
        for (line in log.lines()) {
            val m = entry.find(line)
            if (m != null) {
                flush()
                val msg = m.groupValues[5]
                db = m.groupValues[2]
                when {
                    msg.startsWith("statement: ") -> { proto = "simple"; cur = "s" to StringBuilder(msg.removePrefix("statement: ")) }
                    msg.startsWith("execute ") -> { proto = "extended"; cur = "e" to StringBuilder(msg.substringAfter(": ")) }
                    else -> cur = null
                }
            } else if (cur != null && (line.startsWith("\t") || line.startsWith("    "))) cur!!.second.append('\n').append(line.trim())
        }
        flush()
        return out
    }

    @Test
    fun capture() {
        if (System.getProperty("lethe.capture") != "true") { println("TRAFFIC skipped (set -Dlethe.capture=true)"); return }
        val c = PostgreSQLContainer("postgres:16-alpine").withUsername("test").withPassword("test").withDatabaseName("postgres")
            .withCommand("postgres", "-c", "log_statement=all", "-c", "log_line_prefix=%m|%d|%p|", "-c", "log_min_messages=log")
        c.start()
        try {
            val base = "jdbc:postgresql://${c.host}:${c.getMappedPort(5432)}/"
            val rows = mutableListOf<String>()
            scenarios.forEachIndexed { i, s ->
                val dbName = "cap_$i"
                DriverManager.getConnection(base + "postgres", "test", "test").use { it.createStatement().execute("create database $dbName") }
                val db = BenchDatabase(dbName, base + dbName, "test", "test")
                val result = runCatching { s.run(db) }
                Thread.sleep(400) // let the server flush its log
                val stmts = parse(c.logs).filter { it.first == dbName }
                stmts.forEach { (_, proto, sql) -> rows += listOf(s.client, s.name, proto, esc(sql)).joinToString("\t") }
                println("TRAFFIC ${s.client}/${s.name}: ${if (result.isSuccess) "ok" else "FAILED " + result.exceptionOrNull()?.message?.take(80)}, ${stmts.size} statements")
            }
            File("target").mkdirs(); File("target/traffic-capture.tsv").writeText(rows.joinToString("\n") + "\n")
            println("TRAFFIC total ${rows.size} statements")
        } finally { c.stop() }
    }
}
