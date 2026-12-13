// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

/**
 * Mathematical functions. As in PostgreSQL, a call with a numeric argument is computed exactly (with at least 16 significant digits for the
 * transcendental ones), any other call is computed in double precision, and the integer-only ones (`mod`, `gcd`, `lcm`) keep the integer type.
 */
internal object MathFunctions {
    private val MC = MathContext(60)
    private val LN10: BigDecimal by lazy { lnReduced(BigDecimal.TEN) }
    private enum class K { INT, NUM, FLT, UNK }

    private fun kind(t: PgType): K? = when {
        TypeSupport.isInteger(t) -> K.INT
        t is NumericType -> K.NUM
        t === Float4 || t === Float8 -> K.FLT
        t === UnknownType -> K.UNK
        else -> null
    }

    private fun err(state: String, msg: String): Nothing = throw PgException(state, msg)

    // ---- arbitrary-precision helpers ----

    private fun exp(x: BigDecimal): BigDecimal {
        if (x.abs() > BigDecimal(6000)) err("22003", "value overflows numeric format")
        var halvings = 0; var r = x
        while (r.abs() > BigDecimal("0.5")) { r = r.divide(BigDecimal(2), MathContext(80)); halvings++ }
        val mc = MathContext(80)
        var term = BigDecimal.ONE; var sum = BigDecimal.ONE; var n = 1
        val eps = BigDecimal.ONE.movePointLeft(75)
        while (term.abs() > eps) { term = term.multiply(r, mc).divide(BigDecimal(n), mc); sum = sum.add(term, mc); n++ }
        repeat(halvings) { sum = sum.multiply(sum, mc) }
        return sum
    }

    /** Natural logarithm of a positive number of moderate size, by Newton's method on exp. */
    private fun lnReduced(m: BigDecimal): BigDecimal {
        var y = BigDecimal(Math.log(m.toDouble()))
        val mc = MathContext(80)
        repeat(4) { val e = exp(y); y = y.add(m.subtract(e).multiply(BigDecimal(2)).divide(m.add(e), mc), mc) }
        return y
    }

    private fun ln(x: BigDecimal): BigDecimal {
        val k = x.precision() - x.scale() - 1
        val r = lnReduced(x.movePointLeft(k))
        return if (k == 0) r else r.add(LN10.multiply(BigDecimal(k)), MathContext(80))
    }

    private fun weight(v: BigDecimal): Int = if (v.signum() == 0) 0 else v.precision() - v.scale() - 1

    /** Rounds a transcendental result the way numeric does: 16 significant digits at least, and never fewer decimals than an argument had. */
    private fun finish(v: BigDecimal, argScale: Int, decimalWeight: Int): PgNumeric {
        val rs = maxOf(16 - decimalWeight, argScale, 0).coerceAtMost(1000)
        return PgNumeric.Finite(v.setScale(rs, RoundingMode.HALF_UP))
    }

    /** Logarithms: 16 significant digits counted from the result's magnitude (truncated toward zero, as the estimate is). */
    private fun finishLog(v: BigDecimal, argScale: Int): PgNumeric = finish(v, argScale, if (v.signum() == 0) 0 else Math.log10(v.abs().toDouble()).toInt())

    /** `exp` and `power`: the result's decimal magnitude is estimated from the exponent before computing, as the server does. */
    private fun finishExp(v: BigDecimal, exponent: Double, argScale: Int): PgNumeric = finish(v, argScale, (exponent * 0.4342944819032518).toInt())

    private fun dec(n: PgNumeric): BigDecimal? = (n as? PgNumeric.Finite)?.value

    private fun isIntegral(v: BigDecimal) = v.signum() == 0 || v.stripTrailingZeros().scale() <= 0

    private fun powerNum(x: BigDecimal, y: BigDecimal): BigDecimal {
        if (x.signum() == 0) { if (y.signum() < 0) err("2201F", "zero raised to a negative power is undefined"); return if (y.signum() == 0) BigDecimal.ONE else BigDecimal.ZERO }
        val integral = isIntegral(y)
        if (x.signum() < 0 && !integral) err("2201F", "a negative number raised to a non-integer power yields a complex result")
        if (integral && y.abs() <= BigDecimal(2000)) {
            val n = y.toBigInteger().toInt()
            return if (n >= 0) x.pow(n) else BigDecimal.ONE.divide(x.pow(-n), MathContext(80))
        }
        val mag = exp(y.multiply(ln(x.abs()), MathContext(80)))
        return if (x.signum() < 0 && y.toBigInteger().testBit(0)) mag.negate() else mag
    }

    private val random = java.util.Random()
    private var seeded = false

    private fun nextRandom(): Double = synchronized(random) { if (seeded) random.nextDouble() else java.util.concurrent.ThreadLocalRandom.current().nextDouble() }

    private fun checkFloat(d: Double): Double { if (d.isInfinite()) err("22003", "value out of range: overflow"); return d }

    private val unaryFloat: Map<String, (Double) -> Double> = mapOf(
        "degrees" to { x -> Math.toDegrees(x) }, "radians" to { x -> Math.toRadians(x) },
        "sin" to { x -> trig(x, Math::sin) }, "cos" to { x -> trig(x, Math::cos) }, "tan" to { x -> trig(x, Math::tan) },
        "cot" to { x -> 1.0 / trig(x, Math::tan) },
        "asin" to { x -> inRange(x, Math::asin) }, "acos" to { x -> inRange(x, Math::acos) }, "atan" to { x -> Math.atan(x) },
        "sinh" to { x -> checkFloat(Math.sinh(x)) }, "cosh" to { x -> checkFloat(Math.cosh(x)) }, "tanh" to { x -> Math.tanh(x) },
        "asinh" to { x -> if (x.isInfinite() || x.isNaN() || x == 0.0) x else Math.log(x + Math.sqrt(x * x + 1)).let { if (x < 0) -Math.log(-x + Math.sqrt(x * x + 1)) else it } },
        "acosh" to { x -> if (x < 1) err("22003", "input is out of range") else Math.log(x + Math.sqrt(x * x - 1)) },
        "atanh" to { x -> if (x < -1 || x > 1) err("22003", "input is out of range") else 0.5 * Math.log((1 + x) / (1 - x)) },
    )

    private fun trig(x: Double, f: (Double) -> Double): Double { if (x.isInfinite()) err("22003", "input is out of range"); return f(x) }
    private fun inRange(x: Double, f: (Double) -> Double): Double { if (x < -1 || x > 1) err("22003", "input is out of range"); return f(x) }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun bad(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        val kinds = args.map { kind(it.type) }
        fun arity(range: IntRange) { if (args.size !in range || kinds.any { it == null }) bad() }
        fun flt(i: Int) = a.coerce(args[i], Float8)
        fun num(i: Int) = a.coerce(args[i], NumericType.UNCONSTRAINED)
        val anyNum = kinds.any { it == K.NUM }
        return when (name) {
            "pi" -> { arity(0..0); BCall(Float8, emptyList(), false, name) { _, _ -> Math.PI } }
            "random" -> { arity(0..0); BCall(Float8, emptyList(), false, name) { _, _ -> nextRandom() } }
            "setseed" -> { arity(1..1); BCall(Void, listOf(flt(0)), true, name) { v, _ ->
                val s = v[0] as Double; if (s < -1.0 || s > 1.0) err("22023", "setseed parameter ${if (s == Math.rint(s)) s.toLong().toString() else s.toString()} is out of allowed range [-1,1]")
                synchronized(random) { random.setSeed(java.lang.Double.doubleToLongBits(s)); seeded = true }; Unit } }
            in unaryFloat.keys -> { arity(1..1); val f = unaryFloat.getValue(name); BCall(Float8, listOf(flt(0)), true, name) { v, _ -> f(v[0] as Double) } }
            "atan2" -> { arity(2..2); BCall(Float8, listOf(flt(0), flt(1)), true, name) { v, _ -> Math.atan2(v[0] as Double, v[1] as Double) } }
            "cbrt" -> { arity(1..1); BCall(Float8, listOf(flt(0)), true, name) { v, _ -> Math.cbrt(v[0] as Double) } }
            "sign" -> {
                arity(1..1)
                if (anyNum) BCall(NumericType.UNCONSTRAINED, listOf(num(0)), true, name) { v, _ -> when (val n = v[0] as PgNumeric) { is PgNumeric.Finite -> PgNumeric.Finite(BigDecimal.valueOf(n.value.signum().toLong())); PgNumeric.NegativeInfinity -> PgNumeric.Finite(BigDecimal.valueOf(-1)); PgNumeric.PositiveInfinity -> PgNumeric.Finite(BigDecimal.ONE); else -> n } }
                else BCall(Float8, listOf(flt(0)), true, name) { v, _ -> Math.signum(v[0] as Double) }
            }
            "sqrt" -> {
                arity(1..1)
                if (anyNum) BCall(NumericType.UNCONSTRAINED, listOf(num(0)), true, name) { v, _ ->
                    val n = v[0] as PgNumeric; val d = dec(n) ?: return@BCall n
                    if (d.signum() < 0) err("2201F", "cannot take square root of a negative number")
                    finish(d.sqrt(MC), d.scale(), Math.floorDiv(weight(d), 4) * 2 + 1)
                } else BCall(Float8, listOf(flt(0)), true, name) { v, _ -> val d = v[0] as Double; if (d < 0) err("2201F", "cannot take square root of a negative number"); Math.sqrt(d) }
            }
            "exp" -> {
                arity(1..1)
                if (anyNum) BCall(NumericType.UNCONSTRAINED, listOf(num(0)), true, name) { v, _ -> val n = v[0] as PgNumeric; val d = dec(n) ?: return@BCall n; finishExp(exp(d), d.toDouble(), d.scale()) }
                else BCall(Float8, listOf(flt(0)), true, name) { v, _ -> val d = v[0] as Double; val r = Math.exp(d); if (r.isInfinite() && !d.isInfinite()) err("22003", "value out of range: overflow"); if (r == 0.0 && d > -1e308 && !d.isInfinite()) err("22003", "value out of range: underflow"); r }
            }
            "ln", "log10", "log" -> {
                if (name == "log" && args.size == 2) return logBase(a, args, kinds, ::bad)
                arity(1..1)
                val ten = name != "ln"
                if (anyNum) BCall(NumericType.UNCONSTRAINED, listOf(num(0)), true, name) { v, _ ->
                    val n = v[0] as PgNumeric; val d = dec(n) ?: return@BCall n
                    if (d.signum() == 0) err("2201E", "cannot take logarithm of zero")
                    if (d.signum() < 0) err("2201E", "cannot take logarithm of a negative number")
                    val l = ln(d)
                    finishLog(if (ten) l.divide(LN10, MathContext(80)) else l, d.scale())
                } else BCall(Float8, listOf(flt(0)), true, name) { v, _ ->
                    val d = v[0] as Double
                    if (d == 0.0) err("2201E", "cannot take logarithm of zero")
                    if (d < 0) err("2201E", "cannot take logarithm of a negative number")
                    if (ten) Math.log10(d) else Math.log(d)
                }
            }
            "power", "pow" -> {
                arity(2..2)
                if (anyNum) BCall(NumericType.UNCONSTRAINED, listOf(num(0), num(1)), true, name) { v, _ ->
                    val x = dec(v[0] as PgNumeric); val y = dec(v[1] as PgNumeric)
                    if (x == null || y == null) PgNumeric.NaN else finishExp(powerNum(x, y), y.toDouble() * Math.log(Math.abs(x.toDouble())), maxOf(x.scale(), y.scale()))
                } else BCall(Float8, listOf(flt(0), flt(1)), true, name) { v, _ ->
                    val x = v[0] as Double; val y = v[1] as Double
                    if (x == 0.0 && y < 0) err("2201F", "zero raised to a negative power is undefined")
                    if (x < 0 && !y.isInfinite() && y != Math.rint(y)) err("2201F", "a negative number raised to a non-integer power yields a complex result")
                    val r = Math.pow(x, y)
                    if (r.isInfinite() && !x.isInfinite() && !y.isInfinite()) err("22003", "value out of range: overflow")
                    r
                }
            }
            "mod", "div" -> {
                arity(2..2)
                val ints = kinds.all { it == K.INT }
                if (kinds.any { it == K.FLT }) bad()
                if (name == "mod" && ints) {
                    val t: PgType = if (args.any { it.type === Int8 }) Int8 else if (args.any { it.type === Int4 }) Int4 else Int2
                    BCall(t, listOf(a.coerce(args[0], t), a.coerce(args[1], t)), true, name) { v, _ ->
                        val y = (v[1] as Number).toLong(); if (y == 0L) err("22012", "division by zero")
                        val r = if (y == -1L) 0L else (v[0] as Number).toLong() % y
                        when (t) { Int2 -> r.toShort(); Int4 -> r.toInt(); else -> r }
                    }
                } else BCall(NumericType.UNCONSTRAINED, listOf(num(0), num(1)), true, name) { v, _ ->
                    val x = dec(v[0] as PgNumeric); val y = dec(v[1] as PgNumeric)
                    if (x == null || y == null) return@BCall PgNumeric.NaN
                    if (y.signum() == 0) err("22012", "division by zero")
                    if (name == "mod") PgNumeric.Finite(x.remainder(y).setScale(maxOf(x.scale(), y.scale()), RoundingMode.DOWN))
                    else PgNumeric.Finite(x.divideToIntegralValue(y).setScale(0, RoundingMode.DOWN))
                }
            }
            "gcd", "lcm" -> {
                arity(2..2)
                if (kinds.any { it == K.FLT }) bad()
                val gcd = name == "gcd"
                if (kinds.all { it == K.INT || it == K.UNK } && kinds.any { it == K.INT } && !args.any { it.type === Int2 && kinds.all { k -> k == K.INT } }) {
                    val t: PgType = if (args.any { it.type === Int8 }) Int8 else Int4
                    BCall(t, listOf(a.coerce(args[0], t), a.coerce(args[1], t)), true, name) { v, _ ->
                        val x = BigInteger.valueOf((v[0] as Number).toLong()); val y = BigInteger.valueOf((v[1] as Number).toLong())
                        val g = x.gcd(y)
                        val r = if (gcd) g else if (g.signum() == 0) BigInteger.ZERO else x.divide(g).multiply(y).abs()
                        if (t === Int4) { if (r.bitLength() > 31) throw PgException.outOfRange("integer"); r.toInt() }
                        else { if (r.bitLength() > 63) throw PgException.outOfRange("bigint"); r.toLong() }
                    }
                } else BCall(NumericType.UNCONSTRAINED, listOf(num(0), num(1)), true, name) { v, _ ->
                    val x = dec(v[0] as PgNumeric); val y = dec(v[1] as PgNumeric)
                    if (x == null || y == null) return@BCall PgNumeric.NaN
                    val s = maxOf(x.scale(), y.scale())
                    val xi = x.setScale(s).unscaledValue(); val yi = y.setScale(s).unscaledValue()
                    val g = xi.gcd(yi)
                    val r = if (gcd) g else if (g.signum() == 0) BigInteger.ZERO else xi.divide(g).multiply(yi).abs()
                    PgNumeric.Finite(BigDecimal(r, s))
                }
            }
            "factorial" -> {
                arity(1..1); if (kinds[0] != K.INT && kinds[0] != K.UNK) bad()
                BCall(NumericType.UNCONSTRAINED, listOf(a.coerce(args[0], Int8)), true, name) { v, _ ->
                    val n = v[0] as Long
                    if (n < 0) err("22003", "factorial of a negative number is undefined")
                    if (n > 32177) err("22003", "value overflows numeric format")
                    var r = BigInteger.ONE; for (i in 2..n) r = r.multiply(BigInteger.valueOf(i))
                    PgNumeric.Finite(BigDecimal(r))
                }
            }
            "scale", "min_scale", "trim_scale" -> {
                arity(1..1)
                val ret: PgType = if (name == "trim_scale") NumericType.UNCONSTRAINED else Int4
                BCall(ret, listOf(num(0)), true, name) { v, _ ->
                    val d = dec(v[0] as PgNumeric)
                    when (name) {
                        "scale" -> d?.scale()
                        "min_scale" -> d?.let { if (it.signum() == 0) 0 else it.stripTrailingZeros().scale().coerceAtLeast(0) }
                        else -> if (d == null) v[0] else PgNumeric.Finite(if (d.signum() == 0) BigDecimal.ZERO else d.stripTrailingZeros().let { s -> if (s.scale() < 0) s.setScale(0) else s })
                    }
                }
            }
            "width_bucket" -> {
                arity(4..4)
                if (args[3].type !== Int4 && args[3].type !== Int2 && args[3].type !== UnknownType) bad()
                val count = a.coerce(args[3], Int4)
                if (anyNum || kinds.take(3).all { it == K.INT }) BCall(Int4, listOf(num(0), num(1), num(2), count), true, name) { v, _ ->
                    val op = dec(v[0] as PgNumeric); val b1 = dec(v[1] as PgNumeric); val b2 = dec(v[2] as PgNumeric); val n = v[3] as Int
                    if (n <= 0) err("2201G", "count must be greater than zero")
                    if (op == null || b1 == null || b2 == null) err("2201G", "operand, lower bound, and upper bound cannot be NaN")
                    val c = b1.compareTo(b2)
                    if (c == 0) err("2201G", "lower bound cannot equal upper bound")
                    if (c < 0) when { op < b1 -> 0; op >= b2 -> n + 1; else -> op.subtract(b1).multiply(BigDecimal(n)).divideToIntegralValue(b2.subtract(b1)).toInt() + 1 }
                    else when { op > b1 -> 0; op <= b2 -> n + 1; else -> b1.subtract(op).multiply(BigDecimal(n)).divideToIntegralValue(b1.subtract(b2)).toInt() + 1 }
                } else BCall(Int4, listOf(flt(0), flt(1), flt(2), count), true, name) { v, _ ->
                    val op = v[0] as Double; val b1 = v[1] as Double; val b2 = v[2] as Double; val n = v[3] as Int
                    if (n <= 0) err("2201G", "count must be greater than zero")
                    if (op.isNaN() || b1.isNaN() || b2.isNaN()) err("2201G", "operand, lower bound, and upper bound cannot be NaN")
                    if (b1 == b2) err("2201G", "lower bound cannot equal upper bound")
                    if (b1 < b2) when { op < b1 -> 0; op >= b2 -> n + 1; else -> Math.floor(n * ((op - b1) / (b2 - b1))).toInt() + 1 }
                    else when { op > b1 -> 0; op <= b2 -> n + 1; else -> Math.floor(n * ((b1 - op) / (b1 - b2))).toInt() + 1 }
                }
            }
            else -> null
        }
    }

    /** `log(base, x)`: numeric only. */
    private fun logBase(a: Analyzer, args: List<Bound>, kinds: List<K?>, bad: () -> Nothing): Bound {
        if (kinds.any { it == null }) bad()
        return BCall(NumericType.UNCONSTRAINED, listOf(a.coerce(args[0], NumericType.UNCONSTRAINED), a.coerce(args[1], NumericType.UNCONSTRAINED)), true, "log") { v, _ ->
            val b = dec(v[0] as PgNumeric); val x = dec(v[1] as PgNumeric)
            if (b == null || x == null) return@BCall PgNumeric.NaN
            if (b.signum() == 0 || x.signum() == 0) err("2201E", "cannot take logarithm of zero")
            if (b.signum() < 0 || x.signum() < 0) err("2201E", "cannot take logarithm of a negative number")
            val lb = ln(b)
            if (lb.signum() == 0) err("22012", "division by zero")
            finishLog(ln(x).divide(lb, MathContext(80)), maxOf(b.scale(), x.scale()))
        }
    }
}
