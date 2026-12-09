// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.io.File

/**
 * A development aid, not a test: `-Dprobe.file=queries.sql` runs each line (one statement per line) on real PostgreSQL 16 and on Lethe and prints both answers side by side,
 * so behaviour can be read off the oracle before it is implemented. `-Dprobe.out=file` writes the report there.
 */
@EnabledIfSystemProperty(named = "probe.file", matches = ".+")
class OracleProbeTest {
    private fun answer(c: java.sql.Connection, sql: String): String = try {
        c.createStatement().use { st ->
            if (st.execute(sql)) st.resultSet.use { rs -> val n = rs.metaData.columnCount; buildString { var rows = 0; while (rs.next() && rows < 50) { append((1..n).joinToString(" | ") { rs.getString(it) ?: "<null>" }).append(" ;; "); rows++ } } }
            else "ok ${st.updateCount}"
        }
    } catch (e: java.sql.SQLException) { "ERROR ${e.sqlState}: ${e.message?.lineSequence()?.firstOrNull()}" + ((e as? org.postgresql.util.PSQLException)?.serverErrorMessage?.let { m -> (m.detail?.let { " DETAIL: " + it.replace("\n", " // ") } ?: "") + (m.hint?.let { " HINT: $it" } ?: "") } ?: "") }

    @Test fun probe() {
        val lines = File(System.getProperty("probe.file")).readLines().filter { it.isNotBlank() && !it.startsWith("--") }
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe").also { it.start() }
        val out = StringBuilder()
        val dbs = listOf(oracle, lethe).map { it.createDatabase() }
        val conns = dbs.map { it.connect() }
        val logins = HashMap<String, List<java.sql.Connection?>>()          // `@role statement` runs on a session that logged in as that role
        for (line in lines) {
            val m = Regex("^@(\\w+)(!?) (.*)$").find(line)
            val sql = m?.groupValues?.get(3) ?: line
            val fresh = m != null && m.groupValues[2] == "!"          // `@role! statement`: a new login for this statement only, and the refusal text when it fails
            val errs = HashMap<Int, String>()
            fun login(d: com.sunbeamforce.lethe.bench.BenchDatabase, i: Int): java.sql.Connection? = try { d.connectAs(m!!.groupValues[1]) } catch (e: Exception) { errs[i] = "LOGIN REFUSED " + ((e as? org.postgresql.util.PSQLException)?.sqlState ?: "") + ": " + (e.message?.lineSequence()?.firstOrNull() ?: ""); null }
            val cs = if (m == null) conns else if (fresh) dbs.mapIndexed { i, d -> login(d, i) } else logins.getOrPut(m.groupValues[1]) { dbs.mapIndexed { i, d -> login(d, i) } }
            val a = cs.mapIndexed { i, c -> if (c == null) (errs[i] ?: "LOGIN REFUSED") else answer(c, sql) }
            if (fresh) cs.forEach { runCatching { it?.close() } }
            out.append(if (a[0] == a[1]) "SAME   " else "DIFFER ").append(line).append("\n   oracle: ").append(a[0]).append("\n")
            if (a[0] != a[1]) out.append("   lethe:  ").append(a[1]).append("\n")
        }
        logins.values.forEach { l -> l.forEach { runCatching { it?.close() } } }; conns.forEach { it.close() }; dbs.forEach { runCatching { it.close() } }
        System.getProperty("probe.out")?.let { File(it).writeText(out.toString()) } ?: println(out)
    }
}
