// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.nio.ByteBuffer
import java.util.UUID

/** `refcursor`: the name of an open cursor, text on the wire. */
internal object Refcursor : PgType(1790, "refcursor", -1) {
    override fun parse(input: String, session: Session): Any = input
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}

internal object Bool : PgType(16, "boolean", 1) {
    override fun parse(input: String, session: Session): Any {
        val s = input.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '\u000b' || it == '\u000c' }.lowercase()
        if (s.isEmpty()) throw PgException.invalidInput("boolean", input)
        // Postgres accepts any unambiguous prefix of true/false/yes/no, and on/off in full or as 'of'.
        fun prefix(word: String, min: Int) = s.length >= min && word.startsWith(s)
        return when {
            prefix("true", 1) || prefix("yes", 1) || s == "on" || s == "1" -> true
            prefix("false", 1) || prefix("no", 1) || prefix("off", 2) || s == "0" -> false
            else -> throw PgException.invalidInput("boolean", input)
        }
    }
    override fun format(value: Any, session: Session) = if (value as Boolean) "t" else "f"
    override fun encode(value: Any): ByteArray = byteArrayOf(if (value as Boolean) 1 else 0)
    override fun decode(bytes: ByteArray): Any = bytes[0].toInt() != 0
}

internal object Text : PgType(25, "text", -1) {
    override fun parse(input: String, session: Session): Any {
        if (input.indexOf('\u0000') >= 0) throw PgException(SqlState.CHARACTER_NOT_IN_REPERTOIRE, "invalid byte sequence for encoding \"UTF8\": 0x00")
        return input
    }
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}

/** `bytea` with the default `bytea_output = hex`; input accepts the hex (`\\x4142`) and the escape (`\\101`, `\\\\`) formats, as `byteain`. */
internal object Bytea : PgType(17, "bytea", -1) {
    override fun parse(input: String, session: Session): Any = if (input.startsWith("\\x")) parseHex(input) else parseEscape(input)

    private fun parseHex(input: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 2; val n = input.length
        while (i < n) {
            val c = input[i]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') { i++; continue }       // whitespace between hex pairs is ignored
            val hi = Character.digit(c, 16)
            if (hi < 0 || c.code > 127) throw PgException.invalidParameter("invalid hexadecimal digit: \"$c\"")
            if (i + 1 >= n) throw PgException.invalidParameter("invalid hexadecimal data: odd number of digits")
            val lo = Character.digit(input[i + 1], 16)
            if (lo < 0 || input[i + 1].code > 127) throw PgException.invalidParameter("invalid hexadecimal digit: \"${input[i + 1]}\"")
            out.write(hi * 16 + lo); i += 2
        }
        return out.toByteArray()
    }

    /** Escape format: a backslash followed by three octal digits (first digit 0-3) is a byte, a doubled backslash is one backslash, any other backslash is an error. */
    private fun parseEscape(input: String): ByteArray {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] != '\\'.code.toByte()) { out.write(bytes[i].toInt()); i++; continue }
            if (i + 1 < bytes.size && bytes[i + 1] == '\\'.code.toByte()) { out.write('\\'.code); i += 2; continue }
            val d = IntArray(3) { k -> bytes.getOrNull(i + 1 + k)?.let { it - '0'.code.toByte() } ?: -1 }
            if (d[0] in 0..3 && d[1] in 0..7 && d[2] in 0..7) { out.write(d[0] * 64 + d[1] * 8 + d[2]); i += 4; continue }
            throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type bytea")
        }
        return out.toByteArray()
    }

    override fun format(value: Any, session: Session) = "\\x" + (value as ByteArray).joinToString("") { "%02x".format(it) }
    override fun encode(value: Any): ByteArray = value as ByteArray
    override fun decode(bytes: ByteArray): Any = bytes
}

internal object Uuid : PgType(2950, "uuid", 16) {
    /** Follows Postgres's `string_to_uuid`: optional `{}`, 16 bytes as hex pairs, a hyphen allowed only after each group of four digits except the last. */
    override fun parse(input: String, session: Session): Any {
        fun bad(): Nothing = throw PgException.invalidInput("uuid", input)
        var pos = 0; val n = input.length
        var braces = false
        if (n > 0 && input[0] == '{') { pos++; braces = true }
        val bytes = ByteArray(16)
        for (i in 0 until 16) {
            if (pos + 1 >= n) bad()
            val hi = Character.digit(input[pos], 16); val lo = Character.digit(input[pos + 1], 16)
            if (hi < 0 || lo < 0 || input[pos].code > 127 || input[pos + 1].code > 127) bad()
            bytes[i] = (hi * 16 + lo).toByte(); pos += 2
            if (pos < n && input[pos] == '-' && i % 2 == 1 && i < 15) pos++
        }
        if (braces) { if (pos >= n || input[pos] != '}') bad(); pos++ }
        if (pos != n) bad()
        val b = ByteBuffer.wrap(bytes); return UUID(b.long, b.long)
    }
    override fun format(value: Any, session: Session) = (value as UUID).toString()
    override fun encode(value: Any): ByteArray { val u = value as UUID; return ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array() }
    override fun decode(bytes: ByteArray): Any { val b = ByteBuffer.wrap(bytes); return UUID(b.long, b.long) }
}


/** `oid`: an unsigned 32-bit object identifier, held as a Long. */
internal object Oid : PgType(26, "oid", 4) {
    override fun parse(input: String, session: Session): Any {
        val v = IntegerText.parse(input.trim(), Long.MIN_VALUE, Long.MAX_VALUE, "oid")
        if (v < Int.MIN_VALUE || v > 4294967295L) throw PgException.outOfRangeInput("oid", input)
        return if (v < 0) v + 4294967296L else v
    }
    override fun format(value: Any, session: Session) = (value as Long).toString()
    override fun encode(value: Any): ByteArray = java.nio.ByteBuffer.allocate(4).putInt((value as Long).toInt()).array()
    override fun decode(bytes: ByteArray): Any = java.nio.ByteBuffer.wrap(bytes).int.toLong() and 0xFFFFFFFFL
}


/** `regclass`: a relation identified by oid; text input looks the name up in the running session's catalog. */
internal object RegClass : PgType(2205, "regclass", 4) {
    /** Resolves a relation name to its oid in the session executing the statement (set by the engine around each statement). */
    public val resolver = ThreadLocal<(String) -> Long>()

    override fun parse(input: String, session: Session): Any {
        val s = input.trim()
        if (s.isNotEmpty() && s.all { it.isDigit() }) return s.toLong()
        val r = resolver.get() ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "regclass lookup outside a statement")
        return r(s)
    }
    override fun format(value: Any, session: Session) = (value as Long).toString()
    override fun encode(value: Any): ByteArray = java.nio.ByteBuffer.allocate(4).putInt((value as Long).toInt()).array()
    override fun decode(bytes: ByteArray): Any = java.nio.ByteBuffer.wrap(bytes).int.toLong() and 0xFFFFFFFFL
}


/** `name`: Postgres's 63-byte identifier type; behaves as text here (comparisons with text work, the wire type is `name`). */
internal object Name : PgType(19, "name", 64) {
    override fun parse(input: String, session: Session): Any = Text.parse(input, session)
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}


/** `void`: the result type of functions that return nothing (`pg_advisory_lock`); its value prints as the empty string. */
internal object Void : PgType(2278, "void", 4) {
    override fun parse(input: String, session: Session): Any = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot input a value of type void")
    override fun format(value: Any, session: Session) = ""
    override fun encode(value: Any): ByteArray = ByteArray(0)
    override fun decode(bytes: ByteArray): Any = Unit
}
