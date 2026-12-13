// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.nio.ByteBuffer

/** A Postgres `numeric` value: a finite decimal (its scale is the display scale, always >= 0), NaN, or an infinity (PG 14+). */
internal sealed interface PgNumeric {
    public data class Finite(val value: BigDecimal) : PgNumeric { init { require(value.scale() >= 0) } }
    public data object NaN : PgNumeric
    public data object PositiveInfinity : PgNumeric
    public data object NegativeInfinity : PgNumeric
}

/** `numeric` and `numeric(precision, scale)`. A null precision means unconstrained. */
internal class NumericType(val precision: Int? = null, val scale: Int? = null) : PgType(1700, "numeric", -1) {
    public companion object {
        /** Unconstrained `numeric`. */
        public val UNCONSTRAINED = NumericType()
        private const val NBASE = 10000
        private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'
        /** Limits of Postgres's numeric format: up to 131072 digits before the decimal point and a display scale of at most 16383. */
        private const val MAX_INT_DIGITS = 131072
        private const val MAX_DSCALE = 16383

        private fun overflow(): Nothing = throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "value overflows numeric format")

        /** Parses numeric text input without typmod (`numeric_in`, PG 16): decimal digits with single underscores, optional exponent, NaN/Infinity, and 0x/0o/0b integers. */
        public fun parseText(input: String): PgNumeric {
            val s = input.trim { isSpace(it) }
            when (s.lowercase()) {
                "nan" -> return PgNumeric.NaN
                "infinity", "+infinity", "inf", "+inf" -> return PgNumeric.PositiveInfinity
                "-infinity", "-inf" -> return PgNumeric.NegativeInfinity
            }
            fun bad(): Nothing = throw PgException.invalidInput("numeric", input)
            var i = 0; val n = s.length
            var neg = false
            if (i < n && (s[i] == '+' || s[i] == '-')) { neg = s[i] == '-'; i++ }
            // digits with single underscores between digits (an underscore may also directly follow a base prefix)
            fun digitRun(radix: Int, afterPrefix: Boolean): String {
                val b = StringBuilder()
                var lastUnderscore = false
                while (i < n) {
                    val c = s[i]
                    if (c == '_') {
                        if ((b.isEmpty() && !afterPrefix) || lastUnderscore) bad()
                        if (i + 1 >= n || c.code > 127 || Character.digit(s[i + 1], radix) < 0 || s[i + 1].code > 127) bad()
                        lastUnderscore = true; i++; continue
                    }
                    if (c.code > 127 || Character.digit(c, radix) < 0) break
                    b.append(c); lastUnderscore = false; i++
                }
                return b.toString()
            }
            // non-decimal integers
            if (i + 1 < n && s[i] == '0' && (s[i + 1] == 'x' || s[i + 1] == 'X' || s[i + 1] == 'o' || s[i + 1] == 'O' || s[i + 1] == 'b' || s[i + 1] == 'B')) {
                val radix = when (s[i + 1]) { 'x', 'X' -> 16; 'o', 'O' -> 8; else -> 2 }
                i += 2
                val digits = digitRun(radix, true)
                if (digits.isEmpty() || i != n) bad()
                val v = BigInteger(digits, radix)
                return PgNumeric.Finite(BigDecimal(if (neg) v.negate() else v))
            }
            val intDigits = digitRun(10, false)
            var fracDigits = ""
            var hasPoint = false
            if (i < n && s[i] == '.') { hasPoint = true; i++; fracDigits = digitRun(10, false) }
            if (intDigits.isEmpty() && fracDigits.isEmpty()) bad()
            var exp = BigInteger.ZERO
            if (i < n && (s[i] == 'e' || s[i] == 'E')) {
                i++
                var eneg = false
                if (i < n && (s[i] == '+' || s[i] == '-')) { eneg = s[i] == '-'; i++ }
                val ed = digitRun(10, false)
                if (ed.isEmpty()) bad()
                exp = BigInteger(ed).let { if (eneg) it.negate() else it }
            }
            if (i != n) bad()
            // size limits (checked before building a huge BigDecimal)
            val mantissa = (intDigits + fracDigits).trimStart('0')
            if (mantissa.isEmpty()) {
                // zero keeps its display scale, which is still limited (0.0e-20000 overflows)
                val zs = BigInteger.valueOf(fracDigits.length.toLong()).subtract(exp)
                if (zs > BigInteger.valueOf(MAX_DSCALE.toLong())) overflow()
                return PgNumeric.Finite(BigDecimal.ZERO.setScale(maxOf(0, zs.toInt())))
            }
            if (exp.abs() > BigInteger.valueOf(10_000_000)) overflow()
            val e10 = exp.toInt()
            val pointPos = intDigits.trimStart('0').length + e10        // digits before the decimal point after applying the exponent
            val intDigitsCount = if (intDigits.trimStart('0').isNotEmpty()) pointPos else pointPos - (fracDigits.length - fracDigits.trimStart('0').length)
            if (intDigitsCount > MAX_INT_DIGITS) overflow()
            val dscale = maxOf(0, fracDigits.length - e10)
            if (dscale > MAX_DSCALE) overflow()
            var d = BigDecimal(BigInteger(intDigits + fracDigits), fracDigits.length - e10)
            if (neg) d = d.negate()
            if (d.scale() < 0) d = d.setScale(0)
            return PgNumeric.Finite(d)
        }
    }

    override fun parse(input: String, session: Session): Any = coerce(parseText(input))

    /** Applies the type modifier: round to [scale] (half away from zero) and reject values needing more than [precision] digits. */
    public fun coerce(v: PgNumeric): PgNumeric {
        if (precision == null) return v
        val s = scale ?: 0
        return when (v) {
            is PgNumeric.NaN -> v
            is PgNumeric.PositiveInfinity, is PgNumeric.NegativeInfinity -> throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "numeric field overflow")
            is PgNumeric.Finite -> {
                val r = v.value.setScale(s, RoundingMode.HALF_UP).let { if (it.scale() < 0) it.setScale(0) else it }     // a negative scale rounds to tens, hundreds...; the value is kept with scale 0
                // the rounded value must be below 10^(precision - scale): this also covers a scale larger than the precision (numeric(3,6) holds less than 0.001)
                if (r.abs() >= java.math.BigDecimal.ONE.scaleByPowerOfTen(precision - s)) throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "numeric field overflow")
                PgNumeric.Finite(r)
            }
        }
    }

    override fun format(value: Any, session: Session): String = when (val v = value as PgNumeric) {
        is PgNumeric.NaN -> "NaN"
        is PgNumeric.PositiveInfinity -> "Infinity"
        is PgNumeric.NegativeInfinity -> "-Infinity"
        is PgNumeric.Finite -> v.value.toPlainString()
    }

    /** `numeric_send`: int16 ndigits, int16 weight, uint16 sign, int16 dscale, then ndigits base-10000 digits. */
    override fun encode(value: Any): ByteArray {
        val v = value as PgNumeric
        val special = when (v) { is PgNumeric.NaN -> 0xC000; is PgNumeric.PositiveInfinity -> 0xD000; is PgNumeric.NegativeInfinity -> 0xF000; else -> -1 }
        if (special >= 0) return ByteBuffer.allocate(8).putShort(0).putShort(0).putShort(special.toShort()).putShort(0).array()
        val d = (v as PgNumeric.Finite).value
        val dscale = d.scale()
        val neg = d.signum() < 0
        val plain = d.abs().toPlainString()
        val intPart = plain.substringBefore('.')
        val fracPart = if (plain.contains('.')) plain.substringAfter('.') else ""
        // group the integer part from the right and the fraction from the left, in fours
        val intPadded = intPart.padStart((intPart.length + 3) / 4 * 4, '0')
        val fracPadded = fracPart.padEnd((fracPart.length + 3) / 4 * 4, '0')
        val groups = ArrayList<Int>()
        for (i in intPadded.indices step 4) groups += intPadded.substring(i, i + 4).toInt()
        val intGroups = groups.size
        for (i in fracPadded.indices step 4) groups += fracPadded.substring(i, i + 4).toInt()
        var weight = intGroups - 1
        var start = 0
        while (start < groups.size && groups[start] == 0) { start++; weight-- }
        var end = groups.size
        while (end > start && groups[end - 1] == 0) end--
        val digits = groups.subList(start, end)
        if (digits.isEmpty()) return ByteBuffer.allocate(8).putShort(0).putShort(0).putShort(0).putShort(dscale.toShort()).array()
        val buf = ByteBuffer.allocate(8 + digits.size * 2)
        buf.putShort(digits.size.toShort()).putShort(weight.toShort()).putShort((if (neg) 0x4000 else 0).toShort()).putShort(dscale.toShort())
        digits.forEach { buf.putShort(it.toShort()) }
        return buf.array()
    }

    override fun decode(bytes: ByteArray): Any {
        val b = ByteBuffer.wrap(bytes)
        val n = b.short.toInt(); val weight = b.short.toInt(); val sign = b.short.toInt() and 0xFFFF; val dscale = b.short.toInt()
        when (sign) { 0xC000 -> return PgNumeric.NaN; 0xD000 -> return PgNumeric.PositiveInfinity; 0xF000 -> return PgNumeric.NegativeInfinity }
        var acc = BigDecimal.ZERO
        for (i in 0 until n) acc = acc.add(BigDecimal(b.short.toInt()).scaleByPowerOfTen(4 * (weight - i)))   // each digit is worth NBASE^(weight - i), which may be a fraction
        if (sign == 0x4000) acc = acc.negate()
        return PgNumeric.Finite(acc.setScale(dscale, RoundingMode.UNNECESSARY))
    }

    override fun toString() = if (precision == null) "numeric" else "numeric($precision,${scale ?: 0})"
}
