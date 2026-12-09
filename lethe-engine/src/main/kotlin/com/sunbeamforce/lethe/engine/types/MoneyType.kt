// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer

/** `money`: a count of cents (two fraction digits, `$` and thousands separators as the `en_US` locale prints them). The value is a `Long`. */
internal object Money : PgType(790, "money", 8) {
    private fun bad(input: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type money: \"$input\"")

    override fun parse(input: String, session: Session): Any {
        var s = input.trim()
        var negative = false
        if (s.startsWith("(") && s.endsWith(")")) { negative = true; s = s.substring(1, s.length - 1).trim() }
        if (s.startsWith("-")) { negative = !negative; s = s.substring(1).trim() } else if (s.startsWith("+")) s = s.substring(1).trim()
        if (s.startsWith("$")) s = s.substring(1).trim()
        if (s.startsWith("-")) { negative = !negative; s = s.substring(1).trim() }
        if (s.isEmpty() || !s.all { it.isDigit() || it == ',' || it == '.' } || s.count { it == '.' } > 1 || s.none { it.isDigit() }) throw bad(input)
        val plain = s.replace(",", "")
        val v = BigDecimal(if (plain.startsWith(".")) "0$plain" else if (plain.endsWith(".")) plain + "0" else plain).setScale(2, RoundingMode.HALF_UP).movePointRight(2)
        val signed = if (negative) v.negate() else v
        if (signed > BigDecimal(Long.MAX_VALUE) || signed < BigDecimal(Long.MIN_VALUE)) throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "value \"$input\" is out of range for type money")
        return signed.toLong()
    }

    override fun format(value: Any, session: Session): String {
        val c = value as Long
        val abs = if (c == Long.MIN_VALUE) java.math.BigInteger.valueOf(c).abs() else java.math.BigInteger.valueOf(Math.abs(c))
        val dollars = abs.divide(java.math.BigInteger.valueOf(100)).toString().reversed().chunked(3).joinToString(",").reversed()
        val cents = abs.mod(java.math.BigInteger.valueOf(100)).toInt()
        return (if (c < 0) "-" else "") + "$" + dollars + "." + "%02d".format(cents)
    }

    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong(value as Long).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).long

    private val ones = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val tens = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val scales = listOf("", "thousand", "million", "billion", "trillion", "quadrillion")

    private fun below1000(n: Int): String {
        val parts = ArrayList<String>()
        if (n >= 100) { parts += ones[n / 100]; parts += "hundred" }
        val r = n % 100
        if (r >= 20) { parts += tens[r / 10]; if (r % 10 != 0) parts += ones[r % 10] } else if (r > 0 || n == 0) parts += ones[r]
        return parts.joinToString(" ")
    }

    /** `cash_words`: the amount in English, e.g. `Twelve dollars and fifty cents`. */
    public fun words(cents: Long): String {
        val neg = cents < 0
        val abs = java.math.BigInteger.valueOf(cents).abs()
        val dollars = abs.divide(java.math.BigInteger.valueOf(100)); val c = abs.mod(java.math.BigInteger.valueOf(100)).toInt()
        val sb = StringBuilder()
        if (neg) sb.append("minus ")
        var d = dollars.toLong()
        if (d == 0L) sb.append("zero") else {
            val groups = ArrayList<String>()
            var i = 0
            while (d > 0) { val g = (d % 1000).toInt(); if (g != 0) groups += below1000(g) + (if (scales[i].isNotEmpty()) " " + scales[i] else ""); d /= 1000; i++ }
            sb.append(groups.reversed().joinToString(" "))
        }
        sb.append(if (dollars == java.math.BigInteger.ONE) " dollar" else " dollars").append(" and ").append(below1000(c)).append(if (c == 1) " cent" else " cents")
        return sb.toString().replaceFirstChar { it.uppercaseChar() }
    }
}
