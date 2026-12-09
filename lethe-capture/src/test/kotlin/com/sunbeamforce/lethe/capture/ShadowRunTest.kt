// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.server.LetheServer
import com.sunbeamforce.lethe.server.RecordedStatement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.sql.Types
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The shadow run (Gate G1 item e): the real-client scenarios run against Lethe while every statement is recorded; each recorded statement is then
 * replayed, in order, on real Postgres 16 and the outcomes compared (result rows as text, command tag, or SQLSTATE class; ADR 0005). Parameters are
 * replayed as untyped text so the server infers their types, like a client that sends no parameter OIDs.
 */
class ShadowRunTest {
    private val inScope = setOf("hibernate/schema-create-then-validate", "hibernate/crud-identity-and-sequence-ids", "hibernate/jpql-joins-paging-aggregates", "hibernate/unique-violation-is-sqlstate-23",
        "hibernate/optimistic-lock-conflict", "hibernate/instant-and-offsetdatetime", "flyway/migrate-spring-and-quartz-schemas", "flyway/migrate-timestamptz-alias", "flyway/migrate-partial-unique-index",
        "flyway/info-validate-and-repeat-migrate", "pgjdbc/databasemetadata", "liquibase/update-formatted-sql", "liquibase/update-xml-typical-types")


    @Test fun shadowRun() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val diffs = ArrayList<String>(); var replayed = 0
        // the scenarios connect as user "lethe" (Flyway runs SET ROLE with it), so the oracle needs that role too
        oracle.createDatabase().use { d -> d.connect().use { c -> c.createStatement().use { st -> runCatching { st.execute("create role lethe superuser login") } } } }
        for (sc in scenarios.filter { "${it.client}/${it.name}" in inScope }) {
            val events = CopyOnWriteArrayList<RecordedStatement>()
            LetheServer().use { server ->
                server.recorder = com.sunbeamforce.lethe.server.StatementRecorder { events += it }
                val db = BenchDatabase("lethe", server.jdbcUrl, "lethe", "lethe") {}
                try { sc.run(db) } catch (e: Throwable) { println("SHADOW ${sc.client}/${sc.name}: scenario failed on Lethe: ${e.message?.take(120)}") }
            }
            if (System.getProperty("lethe.shadow.verbose") != null) events.filter { it.sql.contains("search_path", true) }.forEach { println("SHADOWSEQ ${sc.name} conn=${it.connection} ${it.sql.take(100)} ${it.params} -> ${it.rows ?: it.tag ?: it.sqlState}") }
            val odb = oracle.createDatabase()
            try {
                val conns = HashMap<Int, java.sql.Connection>()      // one oracle connection per recorded Lethe connection, so session state (settings, transactions) matches
                try {
                    for (ev in events) {
                        val conn = conns.getOrPut(ev.connection) { odb.connect().also { it.autoCommit = true } }
                        // transaction control and session settings are replayed as they were sent; the scenario drives its own connections serially
                        val got = ShadowCompare.replay(conn, ev); replayed++
                        val skip = ShadowCompare.volatile.any { it.containsMatchIn(ev.sql) }
                        val a = if (skip) ShadowCompare.coarse(ev) else ShadowCompare.comparable(ev)
                        val b = if (skip) ShadowCompare.coarse(got) else ShadowCompare.comparable(got)
                        if (a != b) diffs += "${sc.client}/${sc.name}: ${ev.sql.take(120).replace('\n', ' ')} | params=${ev.params.take(4)} | lethe=${a.take(160)} | postgres=${b.take(160)}"
                    }
                } finally { conns.values.forEach { runCatching { it.close() } } }
            } finally { runCatching { odb.close() } }
            println("SHADOW ${sc.client}/${sc.name}: ${events.size} statements recorded")
        }
        println("SHADOW replayed $replayed statements, ${diffs.size} differ")
        diffs.take(40).forEach { println("SHADOWDIFF $it") }
        assertEquals(emptyList<String>(), diffs, "statements whose outcome differs between Lethe and Postgres 16")
    }
}
