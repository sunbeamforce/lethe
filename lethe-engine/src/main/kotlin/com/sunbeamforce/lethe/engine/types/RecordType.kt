// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.engine.PlRecord
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * A composite value: a row of named fields, the value being a `List<Any?>`. Anonymous ([typeName] null) for `ROW(...)` and whole-row references,
 * named for `CREATE TYPE ... AS (...)`.
 */
internal class RecordType(val fields: List<Pair<String, PgType>>, val typeName: String? = null) : PgType(2249, typeName ?: "record", -1) {
    /** For a named composite type: its schema, and the creating transaction as for tables. */
    public var schema: String = "public"
    public @Volatile var createdBy = 0L

    override fun parse(input: String, session: Session): Any {
        if (typeName == null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "input of anonymous composite types is not implemented")
        fun bad(detail: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "malformed record literal: \"$input\"").withDetail(detail)
        val s = input.trim()
        if (!s.startsWith("(")) throw bad("Missing left parenthesis.")
        var i = 1
        val out = ArrayList<Any?>()
        while (true) {
            if (i >= s.length) throw bad("Unexpected end of input.")
            var text: String? = null          // an empty field is NULL, an empty quoted one is an empty string
            if (s[i] != ',' && s[i] != ')') {
                val sb = StringBuilder(); var quoted = false
                while (i < s.length && (quoted || (s[i] != ',' && s[i] != ')'))) {
                    val c = s[i]
                    when {
                        c == '"' -> { if (quoted && i + 1 < s.length && s[i + 1] == '"') { sb.append('"'); i++ } else quoted = !quoted }
                        c == '\\' && i + 1 < s.length -> { i++; sb.append(s[i]) }
                        else -> sb.append(c)
                    }
                    i++
                }
                if (quoted || i >= s.length) throw bad("Unexpected end of input.")
                text = sb.toString()
            }
            if (out.size >= fields.size) throw bad("Too many columns.")
            out += text?.let { fields[out.size].second.parse(it, session) }
            if (s[i] == ',') { i++; continue }
            i++
            break
        }
        if (out.size < fields.size) throw bad("Too few columns.")
        if (s.substring(i).isNotBlank()) throw bad("Junk after right parenthesis.")
        return out
    }

    @Suppress("UNCHECKED_CAST")
    override fun format(value: Any, session: Session): String = (value as List<Any?>).also {
        // a record whose row type is not known here (an element of a polymorphic array of composites) has no column types to print with
        if (value !is PlRecord && it.size > fields.size) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot print a record whose row type is not known")
    }.mapIndexed { i, v ->
        // an anonymous record (a trigger's OLD and NEW, the loop variable of a PL/pgSQL FOR) carries its own column types
        val type = if (value is PlRecord) value.columns[i].second else fields[i].second
        if (v == null) "" else type.format(v, session).let { s ->
            if (s.isEmpty() || s.any { it == '"' || it == '\\' || it == '(' || it == ')' || it == ',' || it.isWhitespace() }) "\"" + s.replace("\\", "\\\\").replace("\"", "\"\"") + "\"" else s
        }
    }.joinToString(",", "(", ")")

    /** `record_send`: the column count, then each column's type OID and length-prefixed binary value. */
    @Suppress("UNCHECKED_CAST")
    override fun encode(value: Any): ByteArray {
        if (typeName == null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "record binary output is not supported")
        val b = ByteArrayOutputStream(); val d = java.io.DataOutputStream(b)
        val l = value as List<Any?>
        d.writeInt(l.size)
        for ((i, v) in l.withIndex()) { d.writeInt(fields[i].second.oid); if (v == null) d.writeInt(-1) else { val e = fields[i].second.encode(v); d.writeInt(e.size); d.write(e) } }
        return b.toByteArray()
    }

    override fun decode(bytes: ByteArray): Any {
        if (typeName == null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "record binary input is not supported")
        val b = ByteBuffer.wrap(bytes); val n = b.int
        if (n != fields.size) throw PgException("22P03", "wrong number of columns: $n, expected ${fields.size}")
        return List(n) { i -> b.int; val len = b.int; if (len < 0) null else { val e = ByteArray(len); b.get(e); fields[i].second.decode(e) } }
    }
}
