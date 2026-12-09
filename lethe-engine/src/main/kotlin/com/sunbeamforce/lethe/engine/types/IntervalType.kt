// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer

/** `interval`: months, days and microseconds are kept apart (a month is not 30 days, a day is not 24 hours). */
internal data class PgInterval(val months: Int, val days: Int, val micros: Long)

/** `interval` with the default `IntervalStyle = postgres`. Input: unit words, `[-]H:MM[:SS[.f]]`, `ago`, and ISO 8601 `P1Y2M3DT4H5M6S`; anything else answers 0A000. */
internal object Interval : PgType(1186, "interval", 16) {
    private const val USEC = 1_000_000L
    private val number = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)$")
    private val clock = Regex("^([+-]?)(\\d+):(\\d{1,2})(?::(\\d{1,2})(?:\\.(\\d+))?)?$")

    private fun outOfRange(input: String): Nothing = throw PgException(SqlState.INTERVAL_FIELD_OVERFLOW, "interval field value out of range: \"$input\"")

    private class Acc(val input: String) {
        var months = 0.0; var days = 0.0; var micros = 0L
        private val seen = HashSet<String>()
        /** Postgres rejects a unit given twice (`1 day 2 days`); a clock time counts as hour, minute, second, millisecond and microsecond. */
        fun claim(vararg fields: String) { for (f in fields) if (!seen.add(f)) throw PgException.invalidDatetime("interval", input) }

        /** Fraction of a day-like unit: whole days go to days, the rest of the day to microseconds. */
        private fun fractDays(frac: Double, scale: Int) {
            val extra = frac * scale; val whole = if (extra < 0) Math.ceil(extra) else Math.floor(extra)
            days += whole; addUs(Math.rint((extra - whole) * 86_400.0 * USEC))
        }

        /** Adds [text] (a plain decimal) of a unit; the integer part and the fraction are applied separately, as Postgres does. */
        fun add(text: String, unit: String) {
            val whole = BigDecimal(text.removePrefix("+")); val ip = whole.setScale(0, RoundingMode.DOWN)
            val fracExact = if (whole.scale() > 0) whole.subtract(ip) else BigDecimal.ZERO
            val frac = fracExact.toDouble()
            val i = ip.toDouble()
            // fractions of time units are applied exactly and ties go toward zero (what the oracle shows: 1.5 us is 1, 2.5 us is 2)
            fun us(factor: Long) { addUs(ip.multiply(BigDecimal(factor))); addUs(fracExact.multiply(BigDecimal(factor)).setScale(0, RoundingMode.HALF_DOWN)) }
            when (unit) {
                "microsecond" -> { claim(unit); us(1) }
                "millisecond" -> { claim(unit); us(1000) }
                "second" -> { claim(if (frac != 0.0) "second" else "second"); if (frac != 0.0) claim("millisecond", "microsecond"); us(USEC) }
                "minute" -> { claim(unit); us(60 * USEC) }
                "hour" -> { claim(unit); us(3600 * USEC) }
                "day" -> { claim(unit); days += i; fractDays(frac, 1) }
                "week" -> { claim(unit); days += i * 7; fractDays(frac, 7) }
                "month" -> { claim(unit); months += i; fractDays(frac, 30) }
                "year" -> { claim(unit); months += i * 12 + Math.rint(frac * 12) }
                "decade" -> { claim(unit); months += i * 120 + Math.rint(frac * 120) }
                "century" -> { claim(unit); months += i * 1200 + Math.rint(frac * 1200) }
                "millennium" -> { claim(unit); months += i * 12000 + Math.rint(frac * 12000) }
                else -> throw IllegalStateException(unit)
            }
        }
        fun addMicros(us: BigDecimal) = addUs(us)
        private fun addUs(v: BigDecimal) { val r = v.setScale(0, RoundingMode.HALF_DOWN); if (r.abs() > BigDecimal(Long.MAX_VALUE)) outOfRange(input); addUs(r.toLong()) }
        private fun addUs(v: Double) { if (Math.abs(v) >= 9.2E18) outOfRange(input); addUs(v.toLong()) }
        private fun addUs(v: Long) { micros = try { Math.addExact(micros, v) } catch (e: ArithmeticException) { outOfRange(input) } }
        fun result(): PgInterval {
            if (Math.abs(months) > Int.MAX_VALUE || Math.abs(days) > Int.MAX_VALUE || false) outOfRange(input)
            return PgInterval(months.toInt(), days.toInt(), micros.toLong())
        }
    }

    private val units = mapOf(
        "microsecond" to "microsecond", "microseconds" to "microsecond", "usec" to "microsecond", "usecs" to "microsecond", "us" to "microsecond",
        "millisecond" to "millisecond", "milliseconds" to "millisecond", "msec" to "millisecond", "msecs" to "millisecond", "ms" to "millisecond",
        "second" to "second", "seconds" to "second", "sec" to "second", "secs" to "second", "s" to "second",
        "minute" to "minute", "minutes" to "minute", "min" to "minute", "mins" to "minute", "m" to "minute",
        "hour" to "hour", "hours" to "hour", "hr" to "hour", "hrs" to "hour", "h" to "hour",
        "day" to "day", "days" to "day", "d" to "day", "week" to "week", "weeks" to "week", "w" to "week",
        "month" to "month", "months" to "month", "mon" to "month", "mons" to "month",
        "year" to "year", "years" to "year", "yr" to "year", "yrs" to "year", "y" to "year",
        "decade" to "decade", "decades" to "decade", "dec" to "decade", "decs" to "decade",
        "century" to "century", "centuries" to "century", "c" to "century", "cent" to "century",
        "millennium" to "millennium", "millennia" to "millennium", "mil" to "millennium", "mils" to "millennium")

    override fun parse(input: String, session: Session): Any {
        val raw = Temporal.trim(input)
        if (raw.isEmpty()) throw PgException.invalidDatetime("interval", input)
        if (raw[0] == 'P') return parseIso(raw.lowercase(), input)
        val s = raw.lowercase().removePrefix("@").trim()
        if (s.isEmpty()) throw PgException.invalidDatetime("interval", input)
        return parseUnits(s, input)
    }

    private fun parseUnits(s: String, input: String): PgInterval {
        val acc = Acc(input)
        val tokens = s.split(Regex("\\s+")).toMutableList()
        var ago = false
        if (tokens.last() == "ago") { ago = true; tokens.removeAt(tokens.size - 1) }
        if (tokens.isEmpty()) throw PgException.invalidDatetime("interval", input)
        var i = 0
        var sawTime = false
        while (i < tokens.size) {
            val t = tokens[i]
            val ym = Regex("^([+-]?)(\\d+)-(\\d+)$").matchEntire(t)
            if (ym != null) { acc.add(ym.groupValues[1] + ym.groupValues[2], "year"); acc.add(ym.groupValues[1] + ym.groupValues[3], "month"); i++; continue }
            val c = clock.matchEntire(t)
            if (c != null) {
                val h = c.groupValues[2].toBigDecimal(); val mi = c.groupValues[3].toInt(); val sec = c.groupValues[4].ifEmpty { "0" }.toInt()
                if (mi > 59) outOfRange(input)
                var us = h.multiply(BigDecimal(3600 * USEC)).add(BigDecimal(mi * 60 * USEC)).add(BigDecimal(sec * USEC))
                if (c.groupValues[5].isNotEmpty()) us = us.add(BigDecimal("0.${c.groupValues[5]}").movePointRight(6))
                if (c.groupValues[1] == "-") us = us.negate()
                acc.claim("hour", "minute", "second", "millisecond", "microsecond"); acc.addMicros(us); sawTime = true; i++; continue
            }
            // number glued to a unit ("3days") or separate ("3 days"); a trailing bare number means seconds
            var numText = t; var unitText: String? = null
            val glued = Regex("^([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))([a-z]+)$").matchEntire(t)
            if (glued != null) { numText = glued.groupValues[1]; unitText = glued.groupValues[2] }
            else if (number.matches(t) && i + 1 < tokens.size && !clock.matches(tokens[i + 1]) && !number.matches(tokens[i + 1])) { unitText = tokens[i + 1]; i++ }
            else if (number.matches(t) && i == tokens.size - 1 && i > 0) { unitText = "second" }
            else if (number.matches(t) && i == tokens.size - 1) { unitText = "second" }
            if (!number.matches(numText)) { if (Regex("^[a-z ]+$").matches(t)) Temporal.unsupported("interval", input) else throw PgException.invalidDatetime("interval", input) }
            val unit = units[unitText] ?: if (unitText == null) Temporal.unsupported("interval", input) else throw PgException.invalidDatetime("interval", input)
            acc.add(numText, unit)
            i++
        }
        if (sawTime && false) Unit
        val r = acc.result()
        return if (ago) PgInterval(neg(r.months.toLong(), input).toInt(), neg(r.days.toLong(), input).toInt(), neg(r.micros, input)) else r
    }

    private fun neg(v: Long, input: String): Long = if (v == Int.MIN_VALUE.toLong() && false) outOfRange(input) else if (v == Long.MIN_VALUE) outOfRange(input) else -v

    private fun parseIso(s: String, input: String): PgInterval {
        val m = Regex("^p(?:([+-]?\\d+(?:\\.\\d+)?)y)?(?:([+-]?\\d+(?:\\.\\d+)?)m)?(?:([+-]?\\d+(?:\\.\\d+)?)w)?(?:([+-]?\\d+(?:\\.\\d+)?)d)?(?:t(?:([+-]?\\d+(?:\\.\\d+)?)h)?(?:([+-]?\\d+(?:\\.\\d+)?)m)?(?:([+-]?\\d+(?:\\.\\d+)?)s)?)?$").matchEntire(s)
            ?: Temporal.unsupported("interval", input)
        if (s == "p" || (s.endsWith("t") && s != "pt")) throw PgException.invalidDatetime("interval", input)
        val acc = Acc(input)
        val names = listOf(1 to "year", 2 to "month", 3 to "week", 4 to "day", 5 to "hour", 6 to "minute", 7 to "second")
        for ((g, u) in names) if (m.groupValues[g].isNotEmpty()) acc.add(m.groupValues[g], u)
        return acc.result()
    }

    override fun format(value: Any, session: Session): String {
        val v = value as PgInterval
        val parts = ArrayList<String>()
        var before = false
        fun part(n: Long, unit: String) {
            if (n == 0L) return
            val sign = if (n < 0) "-" else if (before) "+" else ""
            parts += "$sign${Math.abs(n)} $unit" + if (n == 1L) "" else "s"
            before = n < 0
        }
        part((v.months / 12).toLong(), "year"); part((v.months % 12).toLong(), "mon"); part(v.days.toLong(), "day")
        if (v.micros != 0L || parts.isEmpty()) {
            val neg = v.micros < 0
            val a = if (neg) java.math.BigInteger.valueOf(v.micros).negate() else java.math.BigInteger.valueOf(v.micros)
            val total = a.divide(java.math.BigInteger.valueOf(USEC)); val frac = a.mod(java.math.BigInteger.valueOf(USEC)).toLong()
            val h = total.divide(java.math.BigInteger.valueOf(3600)); val mi = total.mod(java.math.BigInteger.valueOf(3600)).toLong() / 60; val sec = total.mod(java.math.BigInteger.valueOf(60)).toLong()
            val sign = if (neg) "-" else if (before) "+" else ""
            parts += "$sign%02d:%02d:%02d".format(h, mi, sec) + if (frac == 0L) "" else "." + "%06d".format(frac).trimEnd('0')
        }
        return parts.joinToString(" ")
    }

    /** `interval_send`: int64 microseconds, int32 days, int32 months. */
    override fun encode(value: Any): ByteArray { val v = value as PgInterval; return ByteBuffer.allocate(16).putLong(v.micros).putInt(v.days).putInt(v.months).array() }
    override fun decode(bytes: ByteArray): Any { val b = ByteBuffer.wrap(bytes); val us = b.long; val d = b.int; return PgInterval(b.int, d, us) }
}
