// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.nio.ByteBuffer

/** Shared parser for Postgres's integer input functions (`int2in`, `int4in`, `int8in`; PG16 `pg_strtoint*_safe`). */
internal object IntegerText {
    /**
     * Returns the value, or throws the SQLSTATE Postgres raises for [typeName]. Follows `pg_strtoint*_safe`: whitespace, sign,
     * optional 0x/0o/0b prefix, digits with single underscores between them (also directly after a prefix), whitespace.
     * Overflow is detected while the digits are scanned, so it wins over trailing garbage (`60177xcf2` is out of range for smallint).
     */
    fun parse(input: String, min: Long, max: Long, typeName: String): Long {
        var i = 0; val n = input.length
        while (i < n && isSpace(input[i])) i++
        var neg = false
        if (i < n && (input[i] == '-' || input[i] == '+')) { neg = input[i] == '-'; i++ }
        var radix = 10; var prefixed = false
        if (i + 1 < n && input[i] == '0') {
            when (input[i + 1]) { 'x', 'X' -> radix = 16; 'o', 'O' -> radix = 8; 'b', 'B' -> radix = 2 }
            if (radix != 10) { i += 2; prefixed = true }
        }
        val limit = if (neg) java.math.BigInteger.valueOf(min).negate() else java.math.BigInteger.valueOf(max)
        val r = java.math.BigInteger.valueOf(radix.toLong())
        var acc = java.math.BigInteger.ZERO
        var digits = 0; var lastUnderscore = false; var overflow = false
        while (i < n) {
            val c = input[i]
            if (c == '_') {
                // an underscore must follow a digit (or a base prefix) and be followed by a digit
                if ((digits == 0 && !prefixed) || lastUnderscore) throw PgException.invalidInput(typeName, input)
                if (i + 1 >= n || c.code > 127 || Character.digit(input[i + 1], radix) < 0 || input[i + 1].code > 127) throw PgException.invalidInput(typeName, input)
                lastUnderscore = true; i++; continue
            }
            val d = Character.digit(c, radix)
            if (d < 0 || c.code > 127) break
            acc = acc.multiply(r).add(java.math.BigInteger.valueOf(d.toLong())); digits++; lastUnderscore = false; i++
            if (acc > limit) { overflow = true; break }
        }
        if (overflow) throw PgException.outOfRangeInput(typeName, input)
        if (digits == 0) throw PgException.invalidInput(typeName, input)
        while (i < n && isSpace(input[i])) i++
        if (i != n) throw PgException.invalidInput(typeName, input)
        return (if (neg) acc.negate() else acc).toLong()
    }

    private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'
}

internal object Int2 : PgType(21, "smallint", 2) {
    override fun parse(input: String, session: Session): Any = IntegerText.parse(input, Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong(), "smallint").toShort()
    override fun format(value: Any, session: Session) = (value as Short).toString()
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(2).putShort(value as Short).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).short
}

internal object Int4 : PgType(23, "integer", 4) {
    override fun parse(input: String, session: Session): Any = IntegerText.parse(input, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(), "integer").toInt()
    override fun format(value: Any, session: Session) = (value as Int).toString()
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(4).putInt(value as Int).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).int
}

internal object Int8 : PgType(20, "bigint", 8) {
    override fun parse(input: String, session: Session): Any = IntegerText.parse(input, Long.MIN_VALUE, Long.MAX_VALUE, "bigint")
    override fun format(value: Any, session: Session) = (value as Long).toString()
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong(value as Long).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).long
}
