// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** Operators and helpers of `money`. */
internal object MoneyFunctions {
    private fun overflow(): Nothing = throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "money out of range")

    private fun scaled(m: Long, factor: Double, divide: Boolean): Long {
        val r = Math.rint(if (divide) m / factor else m * factor)
        if (r.isNaN() || r >= 9.223372036854776E18 || r < -9.223372036854776E18) overflow()
        return r.toLong()
    }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        val lm = l0.type === Money; val rm = r0.type === Money
        if (!lm && !rm) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        fun isNum(t: PgType) = t === Int2 || t === Int4 || t === Float4 || t === Float8 || t is NumericType || t === Int8
        fun mon(b: Bound) = if (b.type === Money) b else if (b.type === UnknownType) a.coerce(b, Money) else no()
        when (op) {
            "+", "-" -> {
                val l = mon(l0); val r = mon(r0)
                return BCall(Money, listOf(l, r), true, op) { v, _ ->
                    val x = v[0] as Long; val y = v[1] as Long
                    try { if (op == "+") Math.addExact(x, y) else Math.subtractExact(x, y) } catch (e: ArithmeticException) { overflow() }
                }
            }
            "*" -> {
                val (m, n) = if (lm && isNum(r0.type)) l0 to r0 else if (rm && isNum(l0.type)) r0 to l0 else no()
                if (n.type === Int2 || n.type === Int4) return BCall(Money, listOf(m, a.coerce(n, Int8)), true, op) { v, _ -> try { Math.multiplyExact(v[0] as Long, v[1] as Long) } catch (e: ArithmeticException) { overflow() } }
                return BCall(Money, listOf(m, a.coerce(n, Float8)), true, op) { v, _ -> scaled(v[0] as Long, v[1] as Double, false) }
            }
            "/" -> {
                if (lm && rm) return BCall(Float8, listOf(l0, r0), true, op) { v, _ ->
                    val d = v[1] as Long; if (d == 0L) throw PgException(SqlState.DIVISION_BY_ZERO, "division by zero"); (v[0] as Long).toDouble() / d.toDouble()
                }
                if (!lm || !isNum(r0.type)) no()
                if (r0.type === Int2 || r0.type === Int4) return BCall(Money, listOf(l0, a.coerce(r0, Int8)), true, op) { v, _ ->
                    val d = v[1] as Long; if (d == 0L) throw PgException(SqlState.DIVISION_BY_ZERO, "division by zero"); (v[0] as Long) / d
                }
                return BCall(Money, listOf(l0, a.coerce(r0, Float8)), true, op) { v, _ ->
                    val d = v[1] as Double; if (d == 0.0) throw PgException(SqlState.DIVISION_BY_ZERO, "division by zero"); scaled(v[0] as Long, d, true)
                }
            }
        }
        return null
    }

    fun unaryMinus(x: Bound): Bound? = if (x.type === Money) BCall(Money, listOf(x), true, "-") { v, _ -> val m = v[0] as Long; if (m == Long.MIN_VALUE) overflow() else -m } else null

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? =
        if (name == "cash_words" && args.size == 1) BCall(Text, listOf(a.coerce(args[0], Money)), true, name) { v, _ -> Money.words(v[0] as Long) } else null
}
