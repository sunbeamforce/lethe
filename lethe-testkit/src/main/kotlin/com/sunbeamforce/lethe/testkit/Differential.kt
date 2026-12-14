// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.testkit

import java.math.BigDecimal
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types

/** Where a script runs: anything that can hand out a JDBC connection to a fresh, empty database. */
fun interface SqlTarget {
    fun connect(): Connection
    /** A session logged in as [role] to the database [connect] last opened (statements written `@role statement` run on it). */
    fun connectAs(role: String): Connection = throw UnsupportedOperationException("this target cannot log in as a role")
}

/**
 * How strictly outcomes are compared. [LENIENT] is ADR 0005 as written, for any target (H2 in the bake-off, ...): the SQLSTATE class, decimals by value,
 * floats to 9 digits. [STRICT] is for Lethe against a real PostgreSQL: the whole SQLSTATE, and numbers the way an application sees them (decimals with their
 * scale, doubles to 15 significant digits). Doubles stop at 15 digits because the last digits of the transcendental functions (`exp`, `sin`, ...) come from the
 * platform's maths library and differ between libraries by one unit in the last place. Under [LENIENT] a script can still ask for `-- sqlstate: exact`.
 */
enum class Strictness { LENIENT, STRICT }

/** What one statement did, reduced to what ADR 0005 compares. */
sealed interface Outcome {
    data class Rows(val columns: Int, val labels: List<String>, val rows: List<List<String>>, val ordered: Boolean) : Outcome
    data class Count(val updated: Long) : Outcome
    /** [sqlState] is the 5-character SQLSTATE; under [Strictness.LENIENT] only its class (first two characters) is compared. */
    data class Error(val sqlState: String?, val message: String) : Outcome
}

data class StatementResult(val index: Int, val sql: String, val outcome: Outcome)

/** One statement where the two targets disagree, with the rule from ADR 0005 that applies. */
data class Difference(val index: Int, val sql: String, val rule: String, val oracle: String, val target: String)

data class CaseReport(val name: String, val statements: Int, val differences: List<Difference>) {
    val diverges get() = differences.isNotEmpty()
}

object Differential {

    /** Splits a script into statements, respecting single quotes, dollar quoting and `--` comments. */
    fun split(script: String): List<String> {
        val out = mutableListOf<String>(); val cur = StringBuilder()
        var i = 0; var inQuote = false; var dollar: String? = null
        while (i < script.length) {
            val c = script[i]
            when {
                dollar != null -> {
                    if (script.startsWith(dollar, i)) { cur.append(dollar); i += dollar.length; dollar = null; continue }
                    cur.append(c)
                }
                inQuote -> { cur.append(c); if (c == '\'') { if (script.getOrNull(i + 1) == '\'') { cur.append('\''); i++ } else inQuote = false } }
                c == '\'' -> { inQuote = true; cur.append(c) }
                c == '-' && script.getOrNull(i + 1) == '-' -> { while (i < script.length && script[i] != '\n') i++; continue }
                c == '$' -> {
                    val m = Regex("""^\$[A-Za-z_]*\$""").find(script.substring(i))
                    if (m != null) { dollar = m.value; cur.append(m.value); i += m.value.length; continue } else cur.append(c)
                }
                c == ';' -> { val s = cur.toString().trim(); if (s.isNotEmpty()) out += s; cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        val tail = cur.toString().trim(); if (tail.isNotEmpty()) out += tail
        return out
    }

    /** Normalises one JDBC value. Decimals are compared by numeric value, not by scale (2.0 = 2.00); scale differences are not divergences (docs/compat/normalisation.md). */
    internal fun value(v: Any?, strictness: Strictness = Strictness.LENIENT): String = when (v) {
        null -> "<null>"
        is BigDecimal -> if (strictness == Strictness.STRICT) v.toPlainString() else if (v.signum() == 0) "0" else v.stripTrailingZeros().toPlainString()
        is Double -> String.format(if (strictness == Strictness.STRICT) "%.15g" else "%.9g", v)
        is Float -> String.format("%.6g", v)
        is ByteArray -> v.joinToString("") { "%02x".format(it) }
        is java.sql.Array -> (v.array as? Array<*>)?.joinToString(",", "{", "}") { value(it, strictness) } ?: v.toString()
        is Array<*> -> v.joinToString(",", "{", "}") { value(it, strictness) }
        else -> v.toString()
    }

    fun run(conn: Connection, sql: String, strictness: Strictness = Strictness.LENIENT): Outcome = try {
        conn.createStatement().use { st ->
            if (st.execute(sql)) {
                st.resultSet.use { rs ->
                    val md = rs.metaData
                    val labels = (1..md.columnCount).map { md.getColumnLabel(it).lowercase() }
                    val rows = buildList { while (rs.next()) add((1..md.columnCount).map { value(try { rs.getObject(it).let { o -> if (o is java.sql.SQLXML) o.string else o } } catch (e: AssertionError) { rs.getString(it) }, strictness) }) }
                    val ordered = Regex("""(?i)\border\s+by\b""").containsMatchIn(sql)
                    Outcome.Rows(md.columnCount, labels, if (ordered) rows else rows.sortedBy { it.joinToString("\u0001") }, ordered)
                }
            } else Outcome.Count(st.updateCount.toLong())
        }
    } catch (e: SQLException) {
        try { if (!conn.autoCommit) conn.rollback() } catch (_: SQLException) {}
        Outcome.Error(e.sqlState, (e.message ?: "").lineSequence().first().take(140))
    }

    /** Runs every statement of [script] on [target] and returns the outcomes. */
    fun execute(target: SqlTarget, script: String, strictness: Strictness = Strictness.LENIENT): List<StatementResult> {
        val logins = HashMap<String, Connection?>()
        return try {
            target.connect().use { conn ->
                split(script).mapIndexed { i, s ->
                    val m = Regex("""^@(\w+)(!?)\s+(.*)$""", RegexOption.DOT_MATCHES_ALL).find(s)
                    if (m == null) StatementResult(i + 1, s, run(conn, s, strictness))
                    else if (m.groupValues[2] == "!") {          // `@role! statement`: a new login for this statement alone; a refused login is the outcome
                        val c = try { target.connectAs(m.groupValues[1]) } catch (e: SQLException) { null to Outcome.Error(e.sqlState, (e.message ?: "").lineSequence().first().take(140)) }
                        if (c is Connection) c.use { StatementResult(i + 1, s, run(it, m.groupValues[3], strictness)) } else StatementResult(i + 1, s, (c as Pair<*, *>).second as Outcome)
                    } else {
                        val c = logins.getOrPut(m.groupValues[1]) { try { target.connectAs(m.groupValues[1]) } catch (e: Exception) { null } }
                        StatementResult(i + 1, s, if (c == null) Outcome.Error("08004", "login as ${m.groupValues[1]} refused") else run(c, m.groupValues[3], strictness))
                    }
                }
            }
        } finally { logins.values.forEach { runCatching { it?.close() } } }
    }

    private fun describe(o: Outcome) = when (o) {
        is Outcome.Rows -> "rows(${o.columns} cols, ${o.rows.size} rows) ${o.rows.take(4)}"
        is Outcome.Count -> "count ${o.updated}"
        is Outcome.Error -> "error ${o.sqlState}: ${o.message}"
    }

    /** Compares two outcomes under ADR 0005; returns the rule that fails, or null when they agree. */
    fun compare(o: Outcome, t: Outcome, exact: Boolean = false): String? = when {
        o is Outcome.Error && t is Outcome.Error ->
            if (if (exact) o.sqlState == t.sqlState else o.sqlState?.take(2) == t.sqlState?.take(2)) null else if (exact && o.sqlState?.take(2) == t.sqlState?.take(2)) "3: SQLSTATE differs" else "3: error class differs"
        // under the 17 profile an EXPLAIN that Lethe refuses by design (0A000 "EXPLAIN of ...") is a refusal, not a silently different plan
        o is Outcome.Rows && t is Outcome.Error && t.sqlState == "0A000" && t.message.contains("EXPLAIN of") && (System.getProperty("lethe.postgres.version")?.substringBefore('.')?.toIntOrNull() ?: 16) >= 17 -> null
        o is Outcome.Error || t is Outcome.Error ->
            if (o is Outcome.Error) "1: oracle rejects, target accepts" else "1: oracle accepts, target rejects"
        o is Outcome.Count && t is Outcome.Count -> if (o.updated == t.updated) null else "2: update count differs"
        o is Outcome.Rows && t is Outcome.Rows -> when {
            o.columns != t.columns -> "2: column count differs"
            o.rows != t.rows -> "2: result differs"
            else -> null
        }
        else -> "2: result kind differs"
    }

    fun diff(name: String, script: String, oracle: SqlTarget, target: SqlTarget, strictness: Strictness = Strictness.LENIENT): CaseReport {
        val a = execute(oracle, script, strictness); val b = execute(target, script, strictness)
        val exact = strictness == Strictness.STRICT || script.lineSequence().any { it.trim() == "-- sqlstate: exact" }          // STRICT, or a corpus that asks for the whole SQLSTATE, not just its class
        val diffs = a.zip(b).mapNotNull { (x, y) ->
            compare(x.outcome, y.outcome, exact)?.let { Difference(x.index, x.sql.lineSequence().first().take(100), it, describe(x.outcome), describe(y.outcome)) }
        }
        return CaseReport(name, a.size, diffs)
    }
}
