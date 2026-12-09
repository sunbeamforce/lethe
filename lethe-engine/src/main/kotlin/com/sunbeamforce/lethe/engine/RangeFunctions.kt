// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** Constructors, accessors and operators of the range types. */
internal object RangeFunctions {
    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun lowerBound(r: PgRange) = r.lowerBound()
    private fun upperBound(r: PgRange) = r.upperBound()

    /** `range_merge`: the smallest range holding both. */
    fun merge(t: RangeType, a: PgRange, b: PgRange): PgRange {
        if (a.empty) return b
        if (b.empty) return a
        val lo = if (PgRange.Cmp.bounds(lowerBound(a), lowerBound(b)) <= 0) a else b
        val up = if (PgRange.Cmp.bounds(upperBound(a), upperBound(b)) >= 0) a else b
        return PgRange(lo.lower, up.upper, lo.lowerInc, up.upperInc, lo.lowerInf, up.upperInf, false)
    }

    private fun cmpBounds(x: PgRange.Bound, y: PgRange.Bound) = PgRange.Cmp.bounds(x, y)

    fun contains(a: PgRange, b: PgRange): Boolean {
        if (b.empty) return true
        if (a.empty) return false
        return cmpBounds(a.lowerBound(), b.lowerBound()) <= 0 && cmpBounds(a.upperBound(), b.upperBound()) >= 0
    }

    fun containsElement(a: PgRange, x: Any): Boolean {
        if (a.empty) return false
        if (!a.lowerInf) { val c = TypeSupport.compare(x, a.lower!!); if (c < 0 || (c == 0 && !a.lowerInc)) return false }
        if (!a.upperInf) { val c = TypeSupport.compare(x, a.upper!!); if (c > 0 || (c == 0 && !a.upperInc)) return false }
        return true
    }

    /** `a << b`: every point of [a] is below every point of [b]. */
    fun before(a: PgRange, b: PgRange): Boolean {
        if (a.empty || b.empty || a.upperInf || b.lowerInf) return false
        val c = TypeSupport.compare(a.upper!!, b.lower!!)
        return c < 0 || (c == 0 && !(a.upperInc && b.lowerInc))
    }

    fun overlaps(a: PgRange, b: PgRange): Boolean = !a.empty && !b.empty && !before(a, b) && !before(b, a)

    fun adjacent(a: PgRange, b: PgRange): Boolean {
        if (a.empty || b.empty) return false
        fun touch(x: PgRange, y: PgRange) = !x.upperInf && !y.lowerInf && TypeSupport.compare(x.upper!!, y.lower!!) == 0 && x.upperInc != y.lowerInc
        return touch(a, b) || touch(b, a)
    }

    internal fun union(t: RangeType, a: PgRange, b: PgRange): PgRange {
        if (a.empty) return b
        if (b.empty) return a
        if (!overlaps(a, b) && !adjacent(a, b)) throw PgException("22000", "result of range union would not be contiguous")
        return merge(t, a, b)
    }

    internal fun intersect(t: RangeType, a: PgRange, b: PgRange): PgRange {
        if (a.empty || b.empty || !overlaps(a, b)) return PgRange.EMPTY
        val lo = if (cmpBounds(a.lowerBound(), b.lowerBound()) >= 0) a else b
        val up = if (cmpBounds(a.upperBound(), b.upperBound()) <= 0) a else b
        return t.make(lo.lower, up.upper, lo.lowerInc, up.upperInc)
    }

    private fun minus(t: RangeType, a: PgRange, b: PgRange): PgRange {
        if (a.empty || b.empty) return a
        val l = cmpBounds(a.lowerBound(), b.lowerBound()); val u = cmpBounds(a.upperBound(), b.upperBound())
        if (l < 0 && u > 0) throw PgException("22000", "result of range difference would not be contiguous")
        if (l >= 0 && u <= 0) return PgRange.EMPTY
        if (!overlaps(a, b)) return a
        return if (l >= 0) t.make(b.upper, a.upper, !b.upperInc, a.upperInc) else t.make(a.lower, b.lower, a.lowerInc, !b.lowerInc)
    }

    private fun minusPieces(t: RangeType, a: PgRange, b: PgRange): List<PgRange> {
        if (a.empty || b.empty || !overlaps(a, b)) return listOf(a)
        val l = cmpBounds(a.lowerBound(), b.lowerBound()); val u = cmpBounds(a.upperBound(), b.upperBound())
        if (l < 0 && u > 0) return listOf(t.make(a.lower, b.lower, a.lowerInc, !b.lowerInc), t.make(b.upper, a.upper, !b.upperInc, a.upperInc))
        return listOf(minus(t, a, b)).filter { !it.empty }
    }

    private fun multiBinary(a: Analyzer, op: String, l0: Bound, r0: Bound, mt: MultiRangeType): Bound {
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        val t = mt.range
        fun sameElement(x: PgType) = x === t.subtype || (x is NumericType && t.subtype is NumericType)
        if (op == "@>" && l0.type === mt && sameElement(r0.type)) return BCall(Bool, listOf(l0, a.coerce(r0, t.subtype)), true, op) { v, _ -> (v[0] as PgMultiRange).ranges.any { containsElement(it, v[1]!!) } }
        if (op == "<@" && r0.type === mt && sameElement(l0.type)) return BCall(Bool, listOf(a.coerce(l0, t.subtype), r0), true, op) { v, _ -> (v[1] as PgMultiRange).ranges.any { containsElement(it, v[0]!!) } }
        val setOp = op == "+" || op == "-" || op == "*"
        fun conv(b: Bound): Bound = when {
            b.type === mt -> b
            b.type === t && !setOp -> BCall(mt, listOf(b), true, "multirange") { v, _ -> mt.make(listOf(v[0] as PgRange)) }
            b.type === UnknownType -> a.coerce(b, mt)
            else -> no()
        }
        val l = conv(l0); val r = conv(r0)
        return BCall(if (setOp) mt else Bool, listOf(l, r), true, op) { v, _ ->
            val x = (v[0] as PgMultiRange).ranges; val y = (v[1] as PgMultiRange).ranges
            when (op) {
                "@>" -> y.all { rb -> x.any { contains(it, rb) } }
                "<@" -> x.all { ra -> y.any { contains(it, ra) } }
                "&&" -> x.any { ra -> y.any { overlaps(ra, it) } }
                "<<" -> x.isNotEmpty() && y.isNotEmpty() && before(x.last(), y.first())
                ">>" -> x.isNotEmpty() && y.isNotEmpty() && before(y.last(), x.first())
                "&<" -> x.isNotEmpty() && y.isNotEmpty() && cmpBounds(x.last().upperBound(), y.last().upperBound()) <= 0
                "&>" -> x.isNotEmpty() && y.isNotEmpty() && cmpBounds(x.first().lowerBound(), y.first().lowerBound()) >= 0
                "-|-" -> x.any { ra -> y.any { adjacent(ra, it) } }
                "+" -> mt.make(x + y)
                "*" -> mt.make(x.flatMap { ra -> y.map { intersect(t, ra, it) } })
                else -> { var cur = x; for (rb in y) cur = cur.flatMap { minusPieces(t, it, rb) }; mt.make(cur) }
            }
        }
    }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        val mt0 = (l0.type as? MultiRangeType) ?: (r0.type as? MultiRangeType)
        if (mt0 != null && op in setOf("@>", "<@", "&&", "<<", ">>", "&<", "&>", "-|-", "+", "*", "-")) return multiBinary(a, op, l0, r0, mt0)
        val lr = l0.type as? RangeType; val rr = r0.type as? RangeType
        if (lr == null && rr == null) return null
        if (op !in setOf("@>", "<@", "&&", "<<", ">>", "&<", "&>", "-|-", "+", "*", "-")) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        // a range against one of its elements
        if (op == "@>" && lr != null && rr == null && r0.type !== UnknownType) {
            if (!(r0.type === lr.subtype || (r0.type is NumericType && lr.subtype is NumericType))) no()
            return BCall(Bool, listOf(l0, a.coerce(r0, lr.subtype)), true, op) { v, _ -> containsElement(v[0] as PgRange, v[1]!!) }
        }
        if (op == "<@" && rr != null && lr == null && l0.type !== UnknownType) {
            if (!(l0.type === rr.subtype || (l0.type is NumericType && rr.subtype is NumericType))) no()
            return BCall(Bool, listOf(a.coerce(l0, rr.subtype), r0), true, op) { v, _ -> containsElement(v[1] as PgRange, v[0]!!) }
        }
        val t = lr ?: rr!!
        if ((lr != null && lr !== t) || (rr != null && rr !== t)) no()
        if ((lr == null && l0.type !== UnknownType) || (rr == null && r0.type !== UnknownType)) no()
        val l = a.coerce(l0, t); val r = a.coerce(r0, t)
        val resultType: PgType = when (op) { "+", "*", "-" -> t; else -> Bool }
        return BCall(resultType, listOf(l, r), true, op) { v, _ ->
            val x = v[0] as PgRange; val y = v[1] as PgRange
            when (op) {
                "@>" -> contains(x, y); "<@" -> contains(y, x); "&&" -> overlaps(x, y)
                "<<" -> before(x, y); ">>" -> before(y, x)
                "&<" -> !x.empty && !y.empty && cmpBounds(x.upperBound(), y.upperBound()) <= 0
                "&>" -> !x.empty && !y.empty && cmpBounds(x.lowerBound(), y.lowerBound()) >= 0
                "-|-" -> adjacent(x, y)
                "+" -> union(t, x, y); "*" -> intersect(t, x, y); else -> minus(t, x, y)
            }
        }
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        val custom = PlScopes.session.get()?.db?.rangeTypeNamed(name)
        val mtName = (custom as? MultiRangeType) ?: RangeTypes.multirangeByName(name)
        mtName?.let { mt ->
            if (args.size == 1 && args[0].type === UnknownType) return a.coerce(args[0], mt)
            if (args.any { it.type !== mt.range && it.type !== UnknownType }) noFn(name, args)
            val rs = args.map { a.coerce(it, mt.range) }
            return BCall(mt, rs, false, name) { v, _ -> mt.make(v.filterNotNull().map { it as PgRange }) }
        }
        (args.firstOrNull()?.type as? MultiRangeType)?.let { mt ->
            fun arity(n: Int) { if (args.size != n) noFn(name, args) }
            fun first(m: Any?) = (m as PgMultiRange).ranges.firstOrNull()
            fun last(m: Any?) = (m as PgMultiRange).ranges.lastOrNull()
            return when (name) {
                "lower" -> { arity(1); BCall(mt.range.subtype, listOf(args[0]), true, name) { v, _ -> first(v[0])?.let { if (it.lowerInf) null else it.lower } } }
                "upper" -> { arity(1); BCall(mt.range.subtype, listOf(args[0]), true, name) { v, _ -> last(v[0])?.let { if (it.upperInf) null else it.upper } } }
                "isempty" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> (v[0] as PgMultiRange).isEmpty } }
                "lower_inc" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> first(v[0])?.lowerInc ?: false } }
                "upper_inc" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> last(v[0])?.upperInc ?: false } }
                "lower_inf" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> first(v[0])?.lowerInf ?: false } }
                "upper_inf" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> last(v[0])?.upperInf ?: false } }
                "range_merge" -> { arity(1); BCall(mt.range, listOf(args[0]), true, name) { v, _ -> val f = first(v[0]); val l = last(v[0]); if (f == null || l == null) PgRange.EMPTY else PgRange(f.lower, l.upper, f.lowerInc, l.upperInc, f.lowerInf, l.upperInf, false) } }
                else -> null
            }
        }
        ((custom as? RangeType) ?: RangeTypes.byName(name))?.let { t ->
            if (args.size !in 2..3) noFn(name, args)
            val lo = a.coerce(args[0], t.subtype); val up = a.coerce(args[1], t.subtype)
            val flags = if (args.size == 3) listOf(a.coerce(args[2], Text)) else emptyList()
            return BCall(t, listOf(lo, up) + flags, false, name) { v, _ ->
                val f = if (args.size == 3) (v[2] as String?) ?: throw PgException("22000", "range constructor flags argument must not be null") else "[)"
                if (f.length != 2 || f[0] !in "[(" || f[1] !in "])") throw PgException(SqlState.SYNTAX_ERROR, "invalid range bound flags").also { it.hint = "Valid values are \"[]\", \"[)\", \"(]\", and \"()\"." }
                t.make(v[0], v[1], f[0] == '[', f[1] == ']')
            }
        }
        val first = args.firstOrNull()?.type as? RangeType ?: return null
        fun arity(n: Int) { if (args.size != n) noFn(name, args) }
        return when (name) {
            "lower" -> { arity(1); BCall(first.subtype, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).let { if (it.empty || it.lowerInf) null else it.lower } } }
            "upper" -> { arity(1); BCall(first.subtype, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).let { if (it.empty || it.upperInf) null else it.upper } } }
            "isempty" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).empty } }
            "lower_inc" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).let { !it.empty && it.lowerInc } } }
            "upper_inc" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).let { !it.empty && it.upperInc } } }
            "lower_inf" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).let { !it.empty && it.lowerInf } } }
            "upper_inf" -> { arity(1); BCall(Bool, listOf(args[0]), true, name) { v, _ -> (v[0] as PgRange).let { !it.empty && it.upperInf } } }
            "range_merge" -> { arity(2); BCall(first, listOf(args[0], a.coerce(args[1], first)), true, name) { v, _ -> merge(first, v[0] as PgRange, v[1] as PgRange) } }
            else -> null
        }
    }
}
