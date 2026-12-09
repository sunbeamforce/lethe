// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** Bit, statistical, regression, `any_value` and ordered-set aggregates (`percentile_*`, `mode`, hypothetical `rank` family). */
internal object StatAggregates {
    val names = setOf("bit_and", "bit_or", "bit_xor", "any_value", "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop",
        "corr", "covar_pop", "covar_samp", "regr_slope", "regr_intercept", "regr_r2", "regr_count", "regr_avgx", "regr_avgy", "regr_sxx", "regr_syy", "regr_sxy")

    private val MC = MathContext(60)

    private fun noFunction(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    // ---- interval scaling, as interval_mul and interval_div do it ----

    private fun tsRound(j: Double): Double = Math.rint(j * 1_000_000.0) / 1_000_000.0

    /** [iv] times (or divided by) [factor], the fractions of months spilling into days and of days into time as the server does. */
    fun intervalScale(iv: PgInterval, factor: Double, divide: Boolean): PgInterval {
        fun f(x: Double) = if (divide) x / factor else x * factor
        var month = f(iv.months.toDouble()).toInt().toLong()
        var day = f(iv.days.toDouble()).toInt().toLong()
        var monthRemainderDays = tsRound((f(iv.months.toDouble()) - month) * 30.0)
        var secRemainder = tsRound((f(iv.days.toDouble()) - day + monthRemainderDays - monthRemainderDays.toInt()) * 86_400.0)
        if (Math.abs(secRemainder) >= 86_400.0) { day += (secRemainder / 86_400.0).toInt(); secRemainder -= (secRemainder / 86_400.0).toInt() * 86_400.0 }
        day += monthRemainderDays.toInt()
        val micros = Math.rint(f(iv.micros.toDouble()) + secRemainder * 1_000_000.0).toLong()
        return PgInterval(month.toInt(), day.toInt(), micros)
    }

    fun intervalAdd(a: PgInterval, b: PgInterval) = PgInterval(a.months + b.months, a.days + b.days, a.micros + b.micros)

    private fun weight(v: BigDecimal): Int = if (v.signum() == 0) 0 else v.precision() - v.scale() - 1

    // ---- plain aggregates ----

    fun resolve(a: Analyzer, name: String, args: List<Bound>, distinct: Boolean): AggSpec? {
        if (name !in names) return null
        fun bad(): Nothing = noFunction(name, args)
        fun isIntegral(t: PgType) = t === Int2 || t === Int4 || t === Int8
        fun isStatInput(t: PgType) = TypeSupport.isNumberLike(t) || t === UnknownType
        return when (name) {
            "bit_and", "bit_or", "bit_xor" -> {
                if (args.size != 1) bad()
                val x = if (args[0].type === UnknownType) a.coerce(args[0], Int4) else args[0]
                if (x.type is BitType || x.type is VarbitType) return AggSpec(name, listOf(x), distinct, x.type) { BitStringAgg(name) }
                if (!isIntegral(x.type)) bad()
                AggSpec(name, listOf(x), distinct, x.type) { BitAgg(name, x.type) }
            }
            "any_value" -> { if (args.size != 1) bad(); val x = a.defaultType(args[0]); AggSpec(name, listOf(x), distinct, x.type) { AnyValue() } }
            "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop" -> {
                if (args.size != 1 || !isStatInput(args[0].type)) bad()
                val pop = name.endsWith("_pop"); val sqrt = name.startsWith("stddev")
                val x = if (args[0].type === UnknownType) a.coerce(args[0], NumericType.UNCONSTRAINED) else args[0]
                if (TypeSupport.isFloat(x.type)) AggSpec(name, listOf(a.coerce(x, Float8)), distinct, Float8) { FloatVar(pop, sqrt) }
                else AggSpec(name, listOf(x), distinct, NumericType.UNCONSTRAINED) { NumVar(pop, sqrt, x.type !is NumericType) }
            }
            else -> {
                if (args.size != 2 || !isStatInput(args[0].type) || !isStatInput(args[1].type)) bad()
                val y = a.coerce(args[0], Float8); val x = a.coerce(args[1], Float8)
                AggSpec(name, listOf(y, x), distinct, if (name == "regr_count") Int8 else Float8) { Regr(name) }
            }
        }
    }

    private class BitAgg(val name: String, val type: PgType) : Accumulator {
        var acc: Long? = null
        override fun add(args: Array<Any?>) {
            val v = (args[0] as Number?)?.toLong() ?: return
            acc = acc?.let { when (name) { "bit_and" -> it and v; "bit_or" -> it or v; else -> it xor v } } ?: v
        }
        override fun result(): Any? = acc?.let { when (type) { Int2 -> it.toShort(); Int4 -> it.toInt(); else -> it } }
    }

    private class BitStringAgg(val name: String) : Accumulator {
        var acc: PgBits? = null
        override fun add(args: Array<Any?>) {
            val v = args[0] as PgBits? ?: return
            val cur = acc
            if (cur == null) { acc = v; return }
            if (cur.length != v.length) throw PgException("22026", "cannot ${if (name == "bit_and") "AND" else if (name == "bit_or") "OR" else "XOR"} bit strings of different sizes")
            acc = PgBits.of(cur.length) { i -> when (name) { "bit_and" -> cur.bit(i) and v.bit(i); "bit_or" -> cur.bit(i) or v.bit(i); else -> cur.bit(i) xor v.bit(i) } }
        }
        override fun result(): Any? = acc
    }

    private class AnyValue : Accumulator {
        var v: Any? = null; var set = false
        override fun add(args: Array<Any?>) { if (!set && args[0] != null) { v = args[0]; set = true } }
        override fun result(): Any? = v
    }

    /** `var_*` / `stddev_*` over integers and numerics: exact sums, the result carrying at least 16 significant digits. */
    private class NumVar(val pop: Boolean, val sqrt: Boolean, val fromInt: Boolean) : Accumulator {
        var n = 0L; var sx = BigDecimal.ZERO; var sxx = BigDecimal.ZERO; var dscale = 0; var nan = false
        override fun add(args: Array<Any?>) {
            val raw = args[0] ?: return
            val x = if (fromInt) BigDecimal((raw as Number).toLong()) else when (raw as PgNumeric) { is PgNumeric.Finite -> (raw as PgNumeric.Finite).value; else -> { nan = true; n++; return } }
            n++; sx = sx.add(x); sxx = sxx.add(x.multiply(x)); dscale = maxOf(dscale, x.scale())
        }
        override fun result(): Any? {
            if (n == 0L) return null
            if (nan) return PgNumeric.NaN
            if (!pop && n == 1L) return null
            val num = sxx.multiply(BigDecimal(n)).subtract(sx.multiply(sx))
            if (num.signum() <= 0) return PgNumeric.Finite(BigDecimal.ZERO)
            val den = if (pop) BigDecimal(n).multiply(BigDecimal(n)) else BigDecimal(n).multiply(BigDecimal(n - 1))
            val rs = Arithmetic.divScale(num, den)
            val v = num.divide(den, rs, RoundingMode.HALF_UP)
            return PgNumeric.Finite(if (sqrt) v.sqrt(MC).setScale(rs, RoundingMode.HALF_UP) else v)
        }
    }

    /** The server's `float8_accum` transition, so double results agree to the last digit. */
    private class FloatVar(val pop: Boolean, val sqrt: Boolean) : Accumulator {
        var n = 0.0; var sx = 0.0; var sxx = 0.0
        override fun add(args: Array<Any?>) {
            val v = args[0] as Double? ?: return
            val newN = n + 1.0; val newSx = sx + v
            sxx = if (n > 0.0) { val tmp = v * newN - newSx; sxx + tmp * tmp / (newN * n) } else 0.0
            n = newN; sx = newSx
        }
        override fun result(): Any? {
            if (n == 0.0) return null
            if (!pop && n == 1.0) return null
            val v = sxx / (if (pop) n else n - 1.0)
            return if (sqrt) Math.sqrt(v) else v
        }
    }

    /** `corr`, `covar_*` and `regr_*` on (y, x) pairs, with the server's `float8_regr_accum` transition. */
    private class Regr(val name: String) : Accumulator {
        var n = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        override fun add(args: Array<Any?>) {
            val y = args[0] as Double? ?: return; val x = args[1] as Double? ?: return
            val newN = n + 1.0; val newSx = sx + x; val newSy = sy + y
            if (n > 0.0) {
                val tx = x * newN - newSx; val ty = y * newN - newSy; val scale = 1.0 / (newN * n)
                sxx += tx * tx * scale; syy += ty * ty * scale; sxy += tx * ty * scale
            } else { sxx = 0.0; syy = 0.0; sxy = 0.0 }
            n = newN; sx = newSx; sy = newSy
        }
        override fun result(): Any? {
            if (name == "regr_count") return n.toLong()
            if (n == 0.0) return null
            return when (name) {
                "regr_sxx" -> sxx; "regr_syy" -> syy; "regr_sxy" -> sxy
                "regr_avgx" -> sx / n; "regr_avgy" -> sy / n
                "covar_pop" -> sxy / n
                "covar_samp" -> if (n > 1.0) sxy / (n - 1.0) else null
                "corr" -> if (sxx == 0.0 || syy == 0.0) null else (sxy / Math.sqrt(sxx * syy)).coerceIn(-1.0, 1.0)
                "regr_r2" -> if (sxx == 0.0) null else if (syy == 0.0) 1.0 else (sxy * sxy / (sxx * syy)).coerceAtMost(1.0)
                "regr_slope" -> if (sxx == 0.0) null else sxy / sxx
                "regr_intercept" -> if (sxx == 0.0) null else (sy - sx * (sxy / sxx)) / n
                else -> null
            }
        }
    }

    // ---- ordered-set aggregates ----

    /** `name(direct) WITHIN GROUP (ORDER BY ordered)`: the spec's arguments are the direct ones followed by the ordered expressions. */
    fun resolveOrdered(a: Analyzer, name: String, direct: List<Bound>, ordered: List<Bound>, distinct: Boolean): AggSpec {
        val all = direct + ordered
        fun bad(): Nothing = noFunction(name, all)
        val holder = arrayOfNulls<AggSpec>(1)
        fun make(args: List<Bound>, type: PgType, f: () -> Accumulator): AggSpec = AggSpec(name, args, distinct, type, f).also { holder[0] = it }
        when (name) {
            "percentile_cont", "percentile_disc" -> {
                if (direct.size != 1 || ordered.size != 1) bad()
                val cont = name == "percentile_cont"
                val ft = direct[0].type
                val multi = ft is ArrayType
                val frac = if (multi) a.coerce(direct[0], ArrayType(Float8)) else if (ft === UnknownType || TypeSupport.isNumberLike(ft)) a.coerce(direct[0], Float8) else bad()
                val x = ordered[0]
                val valueType: PgType = if (cont) { if (x.type === Interval) Interval else if (TypeSupport.isNumberLike(x.type) || x.type === UnknownType) Float8 else bad() } else a.defaultType(x).type
                val xb = if (cont && valueType === Float8) a.coerce(x, Float8) else a.defaultType(x)
                return make(listOf(frac, xb), if (multi) ArrayType(valueType) else valueType) { Percentile(cont, multi, valueType === Interval) }
            }
            "mode" -> {
                if (direct.isNotEmpty() || ordered.size != 1) bad()
                val x = a.defaultType(ordered[0])
                return make(listOf(x), x.type) { Mode() }
            }
            "rank", "dense_rank", "percent_rank", "cume_dist" -> {
                if (direct.size != ordered.size || direct.isEmpty()) bad()
                val coerced = direct.indices.map { i -> val t = TypeSupport.commonType(direct[i].type, ordered[i].type) ?: bad(); a.coerce(direct[i], if (t === UnknownType) Text else t) to a.coerce(ordered[i], if (t === UnknownType) Text else t) }
                val type = if (name == "rank" || name == "dense_rank") Int8 else Float8
                return make(coerced.map { it.first } + coerced.map { it.second }, type) { Hypothetical(name, direct.size) { holder[0]!!.order } }
            }
        }
        bad()
    }

    private class Percentile(val cont: Boolean, val multi: Boolean, val interval: Boolean) : Accumulator {
        var fraction: Any? = null; var seen = false
        val values = ArrayList<Any>()
        override fun add(args: Array<Any?>) {
            if (!seen) { fraction = args[0]; seen = true }
            args[1]?.let { values += it }
        }
        private fun one(f: Double?): Any? {
            if (f == null) return null
            if (f.isNaN() || f < 0.0 || f > 1.0) throw PgException("22003", "percentile value ${if (f.isNaN()) "NaN" else BigDecimal(f.toString()).stripTrailingZeros().toPlainString()} is not between 0 and 1")
            val n = values.size
            if (n == 0) return null
            if (!cont) { var row = Math.ceil(f * n).toInt(); if (row <= 0) row = 1; return values[row - 1] }
            val pos = f * (n - 1)
            val lo = Math.floor(pos).toInt(); val hi = Math.ceil(pos).toInt()
            if (lo == hi) return values[lo]
            val prop = pos - lo
            return if (interval) { val l = values[lo] as PgInterval; val h = values[hi] as PgInterval; intervalAdd(l, intervalScale(PgInterval(h.months - l.months, h.days - l.days, h.micros - l.micros), prop, false)) }
            else { val l = values[lo] as Double; val h = values[hi] as Double; if (prop < 0.5) l + (h - l) * prop else h - (h - l) * (1 - prop) }
        }
        override fun result(): Any? = if (multi) (fraction as List<*>?)?.map { one(it as Double?) } else one(fraction as Double?)
    }

    private class Mode : Accumulator {
        val values = ArrayList<Any>()
        override fun add(args: Array<Any?>) { args[0]?.let { values += it } }
        override fun result(): Any? {
            if (values.isEmpty()) return null
            var best = values[0]; var bestCount = 0; var cur = values[0]; var count = 0
            for (v in values) {
                if (TypeSupport.compare(v, cur) == 0) count++ else { cur = v; count = 1 }
                if (count > bestCount) { best = cur; bestCount = count }
            }
            return best
        }
    }

    private class Hypothetical(val name: String, val k: Int, val order: () -> List<Triple<Bound, Boolean, Boolean>>) : Accumulator {
        var hypo: List<Any?>? = null
        val rows = ArrayList<List<Any?>>()
        override fun add(args: Array<Any?>) {
            if (hypo == null) hypo = args.copyOfRange(0, k).toList()
            rows += args.copyOfRange(k, 2 * k).toList()
        }
        private fun cmp(x: List<Any?>, y: List<Any?>): Int {
            for ((i, o) in order().withIndex()) {
                val p = x[i]; val q = y[i]
                val nullsFirst = o.third
                val c = when { p == null && q == null -> 0; p == null -> if (nullsFirst) -1 else 1; q == null -> if (nullsFirst) 1 else -1; else -> TypeSupport.compare(p, q).let { if (o.second) -it else it } }
                if (c != 0) return c
            }
            return 0
        }
        override fun result(): Any? {
            val h = hypo ?: (0 until k).map { null }
            val before = rows.count { cmp(it, h) < 0 }
            val upTo = rows.count { cmp(it, h) <= 0 }
            return when (name) {
                "rank" -> before + 1L
                "dense_rank" -> rows.filter { cmp(it, h) < 0 }.map { r -> r.map { TypeSupport.key(it) } }.toSet().size + 1L
                "percent_rank" -> if (rows.isEmpty()) 0.0 else before.toDouble() / rows.size
                else -> (upTo + 1.0) / (rows.size + 1.0)
            }
        }
    }
}
