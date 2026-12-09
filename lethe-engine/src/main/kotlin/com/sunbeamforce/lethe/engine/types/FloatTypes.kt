// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.nio.ByteBuffer

/** Postgres float input/output: `float8in`/`float4in` grammar and the shortest round-trip output that PG 12+ prints by default. */
internal object FloatText {
    private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'
    private val decimal = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")
    // C's strtod (which Postgres calls) also accepts hexadecimal floats such as 0x10 and 0x1.8p1
    private val hex = Regex("^([+-]?)0[xX]([0-9a-fA-F]+\\.?[0-9a-fA-F]*|\\.[0-9a-fA-F]+)([pP][+-]?\\d+)?$")

    /** Parses [input] for a 64-bit ([isFloat] false) or 32-bit float type; the result is a Double holding the exact float value for 32-bit. */
    fun parse(input: String, typeName: String, isFloat: Boolean): Double {
        val s = input.trim { isSpace(it) }
        if (s.isEmpty()) throw PgException.invalidInput(typeName, input)
        when (s.lowercase()) {
            "nan" -> return Double.NaN
            "infinity", "+infinity", "inf", "+inf" -> return Double.POSITIVE_INFINITY
            "-infinity", "-inf" -> return Double.NEGATIVE_INFINITY
        }
        val text = when {
            decimal.matches(s) -> s
            hex.matches(s) -> if (s.contains('p') || s.contains('P')) s else s + "p0"
            else -> throw PgException.invalidInput(typeName, input)
        }
        val v: Double = if (isFloat) text.toFloat().toDouble() else text.toDouble()
        if (v.isInfinite()) throw PgException.outOfRangeInput(typeName, input)
        if (v == 0.0 && mantissaNonZero(s)) throw PgException.outOfRangeInput(typeName, input)   // underflow to zero
        return v
    }

    private fun mantissaNonZero(s: String): Boolean {
        val m = if (hex.matches(s)) s.substringAfter('x', s.substringAfter('X')).takeWhile { it != 'p' && it != 'P' } else s.takeWhile { it != 'e' && it != 'E' }
        return m.any { if (hex.matches(s)) it in '1'..'9' || it in 'a'..'f' || it in 'A'..'F' else it in '1'..'9' }
    }

    private fun mid(a: BigDecimal, b: BigDecimal) = a.add(b).multiply(BigDecimal("0.5"))

    /**
     * Shortest digits that parse back to [x], strictly inside its rounding interval (Postgres's Ryu rejects a decimal that lies exactly on the
     * boundary: 1e23 prints as 9.999999999999999e+22); the closest such decimal, exact ties to the even last digit.
     * Returns the digit string without trailing zeros and the scientific exponent.
     */
    fun shortestDigits(x: Double, isFloat: Boolean): Pair<String, Int> {
        require(x > 0 && x.isFinite())
        val exact = BigDecimal(x)
        val below = if (isFloat) Math.nextDown(x.toFloat()).toDouble() else Math.nextDown(x)
        val above = if (isFloat) Math.nextUp(x.toFloat()).toDouble() else Math.nextUp(x)
        val low = mid(exact, BigDecimal(below))
        val high = if (above.isInfinite()) exact.add(exact.subtract(BigDecimal(below)).multiply(BigDecimal("0.5"))) else mid(exact, BigDecimal(above))
        for (n in 1..17) {
            val lo = exact.round(MathContext(n, RoundingMode.FLOOR)); val hi = exact.round(MathContext(n, RoundingMode.CEILING))
            val cands = listOf(lo, hi).distinct().filter { it > low && it < high }
            if (cands.isNotEmpty()) {
                val best = cands.minWithOrNull(Comparator { a, b ->
                    val c = a.subtract(exact).abs().compareTo(b.subtract(exact).abs())
                    if (c != 0) c else (lastDigit(a) % 2).compareTo(lastDigit(b) % 2)   // exact tie: even last digit first
                })!!
                val unscaled = best.unscaledValue().toString().trimEnd('0').ifEmpty { "0" }
                return unscaled to (best.precision() - best.scale() - 1)
            }
        }
        throw IllegalStateException("no shortest representation for $x")
    }

    private fun lastDigit(d: BigDecimal): Int = d.unscaledValue().toString().trimEnd('0').last() - '0'

    /** Plain notation when the scientific exponent is in [-4, DIG) with DIG = 15 for float8 and 6 for float4, else d.ddde+XX (Postgres's `float8out`/`float4out`). */
    fun format(x: Double, isFloat: Boolean): String {
        if (x.isNaN()) return "NaN"
        if (x.isInfinite()) return if (x > 0) "Infinity" else "-Infinity"
        if (x == 0.0) return if (1.0 / x < 0) "-0" else "0"
        val neg = x < 0
        val (digits, sci) = shortestDigits(Math.abs(x), isFloat)
        val dig = if (isFloat) 6 else 15
        val body = if (sci >= -4 && sci < dig) {
            if (sci >= 0) { if (digits.length <= sci + 1) digits + "0".repeat(sci + 1 - digits.length) else digits.substring(0, sci + 1) + "." + digits.substring(sci + 1) }
            else "0." + "0".repeat(-sci - 1) + digits
        } else {
            val m = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            m + "e" + (if (sci < 0) "-" else "+") + Math.abs(sci).toString().padStart(2, '0')
        }
        return if (neg) "-$body" else body
    }
}

internal object Float8 : PgType(701, "double precision", 8) {
    override fun parse(input: String, session: Session): Any = FloatText.parse(input, "double precision", false)
    override fun format(value: Any, session: Session) = FloatText.format(value as Double, false)
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putDouble(value as Double).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).double
}

internal object Float4 : PgType(700, "real", 4) {
    override fun parse(input: String, session: Session): Any {
        return FloatText.parse(input, "real", true).toFloat()
    }
    override fun format(value: Any, session: Session) = FloatText.format((value as Float).toDouble(), true)
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(4).putFloat(value as Float).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).float
}
