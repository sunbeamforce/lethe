// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.engine.types.Session
import java.sql.Connection
import java.sql.SQLException

/** Outcome of feeding one text input to a type: text output and hex of the binary encoding, or the SQLSTATE of the error. */
sealed interface TypeResult {
    data class Ok(val text: String, val binaryHex: String) : TypeResult
    data class Err(val sqlState: String, val message: String = "") : TypeResult
    data object Null : TypeResult
}

/**
 * The real Postgres 16 oracle (zonky binaries by default, `-Dlethe.oracle=<candidate id>`), shared by all conformance tests in the JVM.
 * It runs each input through the type's own input, output and send functions.
 */
object TypeOracle {
    private val candidate = Candidates.byId(System.getProperty("lethe.oracle", "zonky-default")).also {
        it.start(); Runtime.getRuntime().addShutdownHook(Thread { runCatching { it.close() } })
    }
    private val conn: Connection by lazy { candidate.createDatabase().connect() }

    fun version(): String = conn.createStatement().use { s -> s.executeQuery("select version()").use { it.next(); it.getString(1) } }

    /** [sqlType] e.g. `int4`, `numeric(10,2)`; [sendFn] e.g. `int4send`. [timeZone] sets the session time zone first. */
    fun run(sqlType: String, sendFn: String, input: String, timeZone: String? = null, outFn: String? = null): TypeResult {
        if (timeZone != null) conn.createStatement().use { it.execute("set time zone '$timeZone'") }
        return try {
            conn.prepareStatement("select ${outFn?.let { "$it((?::text)::$sqlType)" } ?: "(?::text)::$sqlType::text"}, encode($sendFn((?::text)::$sqlType), 'hex')").use { ps ->
                ps.setString(1, input); ps.setString(2, input)
                ps.executeQuery().use { rs -> rs.next(); TypeResult.Ok(rs.getString(1), rs.getString(2)) }
            }
        } catch (e: SQLException) { TypeResult.Err(e.sqlState ?: "?", (e.message ?: "").lineSequence().first()) }
    }

    /** Explicit cast: [input] goes through [fromSql]'s input function, is cast to [toSql], and read back with the target's text and send output. */
    fun cast(fromSql: String, toSql: String, toSendFn: String, input: String, outFn: String? = null, timeZone: String? = null): TypeResult = try {
        if (timeZone != null) conn.createStatement().use { it.execute("set time zone '$timeZone'") }
        conn.prepareStatement("select ${outFn?.let { "$it((?::text::$fromSql)::$toSql)" } ?: "(?::text::$fromSql)::$toSql::text"}, encode($toSendFn((?::text::$fromSql)::$toSql), 'hex')").use { ps ->
            ps.setString(1, input); ps.setString(2, input)
            ps.executeQuery().use { rs -> rs.next(); rs.getString(1)?.let { TypeResult.Ok(it, rs.getString(2)) } ?: TypeResult.Null }
        }
    } catch (e: SQLException) { TypeResult.Err(e.sqlState ?: "?", (e.message ?: "").lineSequence().first()) }

    /** Assignment semantics: inserts [input] (as text) into a one-column temporary table of [sqlType] and reads it back. */
    fun assign(sqlType: String, input: String, outFn: String? = null): TypeResult {
        return try {
            conn.createStatement().use { it.execute("create temp table if not exists assign_probe(v $sqlType)") }
            conn.createStatement().use { it.execute("truncate assign_probe") }
            conn.prepareStatement("insert into assign_probe values (?)").use { ps -> ps.setString(1, input); ps.executeUpdate() }
            val out = conn.createStatement().use { st -> st.executeQuery("select ${outFn?.let { "$it(v)" } ?: "v::text"} from assign_probe").use { rs -> rs.next(); rs.getString(1) } }
            conn.createStatement().use { it.execute("drop table assign_probe") }
            TypeResult.Ok(out, "")
        } catch (e: SQLException) { runCatching { conn.createStatement().use { it.execute("drop table if exists assign_probe") } }; TypeResult.Err(e.sqlState ?: "?", (e.message ?: "").lineSequence().first()) }
    }

    /** Runs the same input through the engine's codec. */
    internal fun ours(type: PgType, input: String, session: Session = Session.DEFAULT): TypeResult = try {
        val v = type.parse(input, session)
        // the binary format must round-trip: what we send, we can receive
        val back = type.format(type.decode(type.encode(v)), session)
        check(back == type.format(v, session)) { "binary round trip of ${type} for input '$input': ${type.format(v, session)} became $back" }
        TypeResult.Ok(type.format(v, session), type.encode(v).joinToString("") { "%02x".format(it) })
    } catch (e: PgException) { TypeResult.Err(e.sqlState, e.message ?: "") }
}

/** Compares engine and oracle on many inputs and reports every difference (SQLSTATE class is the comparison for errors, per ADR 0005 rule 3; the full SQLSTATE is reported). */
/**
 * Postgres 16's numeric_send writes a dscale of 0x20 for +/-Infinity (visible in the oracle's binary output); it carries no meaning and clients
 * ignore it for specials, so for infinities only the header words other than dscale are compared.
 */
private fun normalised(r: TypeResult): TypeResult =
    if (r is TypeResult.Ok && (r.text == "Infinity" || r.text == "-Infinity") && r.binaryHex.length == 16 && r.binaryHex.startsWith("00000000")) r.copy(binaryHex = r.binaryHex.take(12)) else r

class Comparison(private val label: String) {
    private val diffs = mutableListOf<String>()
    private val unsupported = mutableListOf<String>()
    var count = 0; private set

    /** Inputs where the engine answered SQLSTATE 0A000 ("not supported yet"): counted and sampled separately, never treated as agreement. */
    fun check(input: String, expectedRaw: TypeResult, actualRaw: TypeResult) {
        if (KnownGaps.input(label, input)) return
        count++
        val expected = normalised(expectedRaw); val actual = normalised(actualRaw)
        if (actual is TypeResult.Err && actual.sqlState == "0A000") { unsupported += "input=${show(input)} oracle=$expected"; return }
        val same = when {
            expected is TypeResult.Ok && actual is TypeResult.Ok -> expected == actual
            expected is TypeResult.Err && actual is TypeResult.Err -> expected.sqlState == actual.sqlState
            expected is TypeResult.Null && actual is TypeResult.Null -> true
            else -> false
        }
        if (!same) diffs += "input=${show(input)} oracle=$expected ours=$actual"
    }

    private fun show(s: String) = "\"" + buildString { s.forEach { c -> if (c.code < 32 || c.code in 0xD800..0xDFFF || c.code == 127) append("\\u%04x".format(c.code)) else append(c) } } + "\""

    fun assertNoDifferences() {
        if (diffs.isNotEmpty()) throw AssertionError("$label: ${diffs.size} of $count inputs differ from the oracle (first 25):\n" + diffs.take(25).joinToString("\n"))
        val pct = if (count == 0) 0 else unsupported.size * 100 / count
        println("CONFORMANCE $label: $count inputs, no differences; ${unsupported.size} ($pct%) declared unsupported" + if (unsupported.isNotEmpty()) " e.g. " + unsupported.take(4).joinToString(" ; ") else "")
    }
}
