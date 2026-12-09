// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** Operators and functions on bit strings (`bit`, `bit varying`). */
internal object BitFunctions {
    private fun isBits(t: PgType) = t is BitType || t is VarbitType

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun sub(b: PgBits, start: Int, len: Int?): PgBits {
        if (len != null && len < 0) throw PgException("22011", "negative substring length not allowed")
        val from = maxOf(start, 1) - 1
        val end = if (len == null) b.length else minOf(b.length.toLong(), start.toLong() - 1 + len).toInt()
        return if (from >= end) PgBits(0, ByteArray(0)) else PgBits.of(end - from) { b.bit(from + it) }
    }

    private fun concat(x: PgBits, y: PgBits): PgBits = PgBits.of(x.length + y.length) { if (it < x.length) x.bit(it) else y.bit(it - x.length) }

    private fun shift(x: PgBits, n: Int): PgBits = PgBits.of(x.length) { i -> val s = i + n; if (s in 0 until x.length) x.bit(s) else 0 }   // n > 0 shifts left

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        val lb = isBits(l0.type); val rb = isBits(r0.type)
        if (!lb && !rb) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        when (op) {
            "&", "|", "#" -> {
                val l = if (lb) l0 else if (l0.type === UnknownType) a.coerce(l0, BitTypes.Bit) else no()
                val r = if (rb) r0 else if (r0.type === UnknownType) a.coerce(r0, BitTypes.Bit) else no()
                val rt = TypeSupport.commonType(l.type, r.type) ?: no()
                val word = when (op) { "&" -> "AND"; "|" -> "OR"; else -> "XOR" }
                return BCall(rt, listOf(l, r), true, op) { v, _ ->
                    val x = v[0] as PgBits; val y = v[1] as PgBits
                    if (x.length != y.length) throw PgException("22026", "cannot $word bit strings of different sizes")
                    PgBits.of(x.length) { i -> when (op) { "&" -> x.bit(i) and y.bit(i); "|" -> x.bit(i) or y.bit(i); else -> x.bit(i) xor y.bit(i) } }
                }
            }
            "<<", ">>" -> {
                if (!lb || !(r0.type === Int4 || r0.type === Int2 || r0.type === UnknownType)) no()
                return BCall(l0.type, listOf(l0, a.coerce(r0, Int4)), true, op) { v, _ -> shift(v[0] as PgBits, if (op == "<<") v[1] as Int else -(v[1] as Int)) }
            }
            "||" -> {
                val l = if (lb) l0 else if (l0.type === UnknownType) a.coerce(l0, BitTypes.Varbit) else return null
                val r = if (rb) r0 else if (r0.type === UnknownType) a.coerce(r0, BitTypes.Varbit) else return null
                return BCall(BitTypes.Varbit, listOf(l, r), true, op) { v, _ -> concat(v[0] as PgBits, v[1] as PgBits) }
            }
        }
        return null
    }

    fun unaryNot(a: Analyzer, x: Bound): Bound? =
        if (isBits(x.type)) BCall(x.type, listOf(x), true, "~") { v, _ -> (v[0] as PgBits).let { b -> PgBits.of(b.length) { 1 - b.bit(it) } } } else null

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (args.isEmpty() || !isBits(args[0].type)) return null
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        fun int(i: Int) = a.coerce(args[i], Int4)
        return when (name) {
            "bit_length", "length" -> { arity(1); BCall(Int4, listOf(args[0]), true, name) { v, _ -> (v[0] as PgBits).length } }
            "octet_length" -> { arity(1); BCall(Int4, listOf(args[0]), true, name) { v, _ -> ((v[0] as PgBits).length + 7) / 8 } }
            "bit_count" -> { arity(1); BCall(Int8, listOf(args[0]), true, name) { v, _ -> (v[0] as PgBits).let { b -> (0 until b.length).count { b.bit(it) == 1 }.toLong() } } }
            "substring", "substr" -> { arity(2, 3); BCall(BitTypes.Varbit, listOf(args[0], int(1)) + (if (args.size == 3) listOf(int(2)) else emptyList()), true, name) { v, _ -> sub(v[0] as PgBits, v[1] as Int, v.getOrNull(2) as Int?) } }
            "position", "strpos" -> { arity(2); BCall(Int4, listOf(args[0], a.coerce(args[1], BitTypes.Bit)), true, name) { v, _ ->
                // position(sub in str): the call arrives as (string, substring)
                val s = v[0] as PgBits; val p = v[1] as PgBits
                if (p.length == 0) 1 else (0..s.length - p.length).firstOrNull { i -> (0 until p.length).all { s.bit(i + it) == p.bit(it) } }?.plus(1) ?: 0
            } }
            "overlay" -> { arity(3, 4); BCall(BitTypes.Varbit, listOf(args[0], a.coerce(args[1], BitTypes.Varbit), int(2)) + (if (args.size == 4) listOf(int(3)) else emptyList()), true, name) { v, _ ->
                val s = v[0] as PgBits; val r = v[1] as PgBits; val from = v[2] as Int; val len = (v.getOrNull(3) as Int?) ?: r.length
                if (len < 0) throw PgException("22011", "negative substring length not allowed")
                concat(concat(sub(s, 1, from - 1), r), sub(s, from + len, null))
            } }
            "get_bit" -> { arity(2); BCall(Int4, listOf(args[0], int(1)), true, name) { v, _ ->
                val b = v[0] as PgBits; val i = v[1] as Int
                if (i < 0 || i >= b.length) throw PgException("2202E", "bit index $i out of valid range (0..${b.length - 1})")
                b.bit(i)
            } }
            "set_bit" -> { arity(3); BCall(args[0].type, listOf(args[0], int(1), int(2)), true, name) { v, _ ->
                val b = v[0] as PgBits; val i = v[1] as Int; val n = v[2] as Int
                if (i < 0 || i >= b.length) throw PgException("2202E", "bit index $i out of valid range (0..${b.length - 1})")
                if (n != 0 && n != 1) throw PgException("22023", "new bit must be 0 or 1")
                PgBits.of(b.length) { if (it == i) n else b.bit(it) }
            } }
            else -> null
        }
    }
}
