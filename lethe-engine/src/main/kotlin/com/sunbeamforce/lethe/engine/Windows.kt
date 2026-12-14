// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal

/** A bound window frame: ROWS, RANGE or GROUPS between two boundaries (offsets bound as expressions), with an exclusion. */
internal class WFrame(val mode: com.sunbeamforce.lethe.sql.Expr.FrameMode, val startKind: com.sunbeamforce.lethe.sql.Expr.FrameBound.Kind, val startOffset: Bound?, val endKind: com.sunbeamforce.lethe.sql.Expr.FrameBound.Kind,
                      val endOffset: Bound?, val exclude: com.sunbeamforce.lethe.sql.Expr.FrameExclude)

/** Evaluation of window functions over the input rows: partition, order, frame, and the ranking, offset and aggregate functions. */
internal object Windows {
    private typealias K = com.sunbeamforce.lethe.sql.Expr.FrameBound.Kind

    val rankingNames = setOf("row_number", "rank", "dense_rank", "percent_rank", "cume_dist", "ntile", "lag", "lead", "first_value", "last_value", "nth_value")

    fun apply(rows: List<Array<Any?>>, w: WindowContext, ctx: EvalContext): List<Array<Any?>> {
        val width = w.inputWidth
        val out = rows.map { r -> r.copyOf(width + w.calls.size) }
        for ((wi, call) in w.calls.withIndex()) {
            val groups = LinkedHashMap<List<Any?>, MutableList<Int>>()
            for ((i, r) in rows.withIndex()) groups.getOrPut(call.partition.map { TypeSupport.key(it.eval(r, ctx)) }) { ArrayList() }.add(i)
            for (idx in groups.values) partition(rows, out, idx, call, width + wi, ctx)
        }
        return out
    }

    private fun nullable(v: Any?) = v == null

    private fun partition(rows: List<Array<Any?>>, out: List<Array<Any?>>, idx: List<Int>, call: WindowCall, col: Int, ctx: EvalContext) {
        val keyed = idx.map { i -> i to Array(call.order.size) { call.order[it].first.eval(rows[i], ctx) } }
        val cmp = Comparator<Pair<Int, Array<Any?>>> { x, y ->
            for (k in call.order.indices) {
                val (_, desc, nullsFirst) = call.order[k]; val p = x.second[k]; val q = y.second[k]
                val c = when { p == null && q == null -> 0; p == null -> if (nullsFirst) -1 else 1; q == null -> if (nullsFirst) 1 else -1; else -> TypeSupport.compare(p, q, call.order[k].first.collation).let { if (desc) -it else it } }
                if (c != 0) return@Comparator c
            }
            0
        }
        val sorted = if (call.order.isEmpty()) keyed else keyed.sortedWith(cmp)
        val n = sorted.size
        // peer groups: rows that tie on the ORDER BY (all rows are peers without one)
        val gStart = IntArray(n); val gEnd = IntArray(n); val gIndex = IntArray(n); var groups = 0
        run {
            var s = 0
            while (s < n) { var e = s; while (e + 1 < n && (call.order.isEmpty() || cmp.compare(sorted[s], sorted[e + 1]) == 0)) e++; for (k in s..e) { gStart[k] = s; gEnd[k] = e; gIndex[k] = groups }; groups++; s = e + 1 }
        }
        fun row(p: Int) = rows[sorted[p].first]
        fun set(p: Int, v: Any?) { out[sorted[p].first][col] = v }
        val frame = call.frame
        val offsets = frame?.let { f -> f.startOffset?.eval(emptyArray(), ctx) to f.endOffset?.eval(emptyArray(), ctx) }
        fun frameOf(p: Int): List<Int> = if (frame == null) (0..gEnd[p]).toList() else frameRows(p, n, frame, offsets!!, sorted.map { it.second }, call, gStart, gEnd, gIndex, groups)

        when (call.name) {
            "row_number" -> for (p in 0 until n) set(p, (p + 1).toLong())
            "rank" -> for (p in 0 until n) set(p, gStart[p] + 1L)
            "dense_rank" -> for (p in 0 until n) set(p, gIndex[p] + 1L)
            "percent_rank" -> for (p in 0 until n) set(p, if (n <= 1) 0.0 else gStart[p].toDouble() / (n - 1))
            "cume_dist" -> for (p in 0 until n) set(p, (gEnd[p] + 1).toDouble() / n)
            "ntile" -> {
                val buckets = (call.args[0].eval(row(0), ctx) as Number?)?.toLong()
                if (buckets != null) {
                    if (buckets <= 0) throw PgException("22014", "argument of ntile must be greater than zero")
                    val base = n / buckets; val extra = n % buckets
                    var p = 0; var b = 1L
                    while (p < n) { val size = base + if (b <= extra) 1 else 0; for (k in 0 until size.toInt()) { if (p < n) set(p, b.toInt()); p++ }; b++ }
                }
            }
            "lag", "lead" -> for (p in 0 until n) {
                val off = if (call.args.size > 1) (call.args[1].eval(row(p), ctx) as Number?)?.toInt() else 1
                val target = if (off == null) null else if (call.name == "lag") p - off else p + off
                set(p, if (target != null && target in 0 until n) call.args[0].eval(row(target), ctx) else if (call.args.size > 2) call.args[2].eval(row(p), ctx) else null)
            }
            "first_value" -> for (p in 0 until n) set(p, frameOf(p).firstOrNull()?.let { call.args[0].eval(row(it), ctx) })
            "last_value" -> for (p in 0 until n) set(p, frameOf(p).lastOrNull()?.let { call.args[0].eval(row(it), ctx) })
            "nth_value" -> for (p in 0 until n) {
                val nth = (call.args[1].eval(row(p), ctx) as Number?)?.toInt()
                if (nth != null && nth <= 0) throw PgException("22016", "argument of nth_value must be greater than zero")
                set(p, nth?.let { frameOf(p).getOrNull(it - 1) }?.let { call.args[0].eval(row(it), ctx) })
            }
            else -> {
                val spec = call.agg!!
                if (frame == null) {
                    // the default frame (RANGE UNBOUNDED PRECEDING to CURRENT ROW): one growing accumulator, the result shared by each peer group
                    val acc = spec.newAccumulator(); var q = 0
                    while (q < n) { val e = gEnd[q]; for (k in q..e) spec.input(row(k), ctx)?.let { acc.add(it) }; val res = acc.result(); for (k in q..e) set(k, res); q = e + 1 }
                } else for (p in 0 until n) { val acc = spec.newAccumulator(); for (k in frameOf(p)) spec.input(row(k), ctx)?.let { acc.add(it) }; set(p, acc.result()) }
            }
        }
    }

    /** A RANGE ordering key or offset: a finite number, an infinity, or NaN (which sorts after everything, as in PostgreSQL). */
    private sealed interface WNum {
        data class Fin(val v: BigDecimal) : WNum
        data object NegInf : WNum
        data object PosInf : WNum
        data object NaN : WNum
    }

    private fun wcmp(a: WNum, b: WNum): Int {
        fun rank(x: WNum) = when (x) { WNum.NegInf -> 0; is WNum.Fin -> 1; WNum.PosInf -> 2; WNum.NaN -> 3 }
        val ra = rank(a); val rb = rank(b)
        return if (ra != rb) ra.compareTo(rb) else if (a is WNum.Fin && b is WNum.Fin) a.v.compareTo(b.v) else 0
    }

    private fun wdouble(d: Double): WNum = when { d.isNaN() -> WNum.NaN; d == Double.POSITIVE_INFINITY -> WNum.PosInf; d == Double.NEGATIVE_INFINITY -> WNum.NegInf; else -> WNum.Fin(BigDecimal(d)) }

    private fun number(v: Any?): WNum? = when (v) {
        null -> null
        is Short -> WNum.Fin(BigDecimal(v.toInt())); is Int -> WNum.Fin(BigDecimal(v)); is Long -> WNum.Fin(BigDecimal(v))
        is Float -> wdouble(v.toDouble()); is Double -> wdouble(v)
        is PgNumeric.Finite -> WNum.Fin(v.value)
        is PgNumeric.NaN -> WNum.NaN; is PgNumeric.PositiveInfinity -> WNum.PosInf; is PgNumeric.NegativeInfinity -> WNum.NegInf
        else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "RANGE with offset PRECEDING/FOLLOWING is only supported for numeric ordering columns here")
    }

    /** The sorted positions in the frame of the row at position [p] (ascending), after the frame's exclusion. */
    private fun frameRows(p: Int, n: Int, f: WFrame, offsets: Pair<Any?, Any?>, keys: List<Array<Any?>>, call: WindowCall, gStart: IntArray, gEnd: IntArray, gIndex: IntArray, groups: Int): List<Int> {
        fun off(v: Any?, what: String): Long { val l = (v as Number?)?.toLong() ?: throw PgException("22013", "frame $what offset must not be null"); if (l < 0) throw PgException("22013", "frame $what offset must not be negative"); return l }
        var lo: Int; var hi: Int
        when (f.mode) {
            com.sunbeamforce.lethe.sql.Expr.FrameMode.ROWS -> {
                lo = when (f.startKind) { K.UNBOUNDED_PRECEDING -> 0; K.PRECEDING -> (p - off(offsets.first, "starting")).coerceAtLeast(0).toInt(); K.CURRENT_ROW -> p; K.FOLLOWING -> (p + off(offsets.first, "starting")).coerceAtMost(n.toLong()).toInt(); K.UNBOUNDED_FOLLOWING -> n }
                hi = when (f.endKind) { K.UNBOUNDED_FOLLOWING -> n - 1; K.FOLLOWING -> (p + off(offsets.second, "ending")).coerceAtMost(n - 1L).toInt(); K.CURRENT_ROW -> p; K.PRECEDING -> (p - off(offsets.second, "ending")).toInt(); K.UNBOUNDED_PRECEDING -> -1 }
            }
            com.sunbeamforce.lethe.sql.Expr.FrameMode.GROUPS -> {
                val g = gIndex[p]
                fun startOf(group: Int) = if (group < 0) 0 else if (group >= groups) n else (0 until n).first { gIndex[it] == group }
                fun endOf(group: Int) = if (group >= groups) n - 1 else if (group < 0) -1 else (n - 1 downTo 0).first { gIndex[it] == group }
                lo = when (f.startKind) { K.UNBOUNDED_PRECEDING -> 0; K.PRECEDING -> startOf((g - off(offsets.first, "starting")).toInt().coerceAtLeast(0)); K.CURRENT_ROW -> gStart[p]; K.FOLLOWING -> startOf((g + off(offsets.first, "starting")).coerceAtMost(groups.toLong()).toInt()); K.UNBOUNDED_FOLLOWING -> n }
                hi = when (f.endKind) { K.UNBOUNDED_FOLLOWING -> n - 1; K.FOLLOWING -> endOf((g + off(offsets.second, "ending")).coerceAtMost(groups.toLong()).toInt()); K.CURRENT_ROW -> gEnd[p]; K.PRECEDING -> endOf((g - off(offsets.second, "ending")).toInt()); K.UNBOUNDED_PRECEDING -> -1 }
            }
            com.sunbeamforce.lethe.sql.Expr.FrameMode.RANGE -> {
                val needsKey = f.startKind == K.PRECEDING || f.startKind == K.FOLLOWING || f.endKind == K.PRECEDING || f.endKind == K.FOLLOWING
                if (needsKey && call.order.size != 1) throw PgException("42P20", "RANGE with offset PRECEDING/FOLLOWING requires exactly one ORDER BY column")
                val desc = call.order.firstOrNull()?.second ?: false
                val cur = if (needsKey) number(keys[p][0]) else null
                fun target(kind: K, o: Any?, what: String): WNum? {
                    val d = number(o) ?: throw PgException("22013", "frame $what offset must not be null")
                    if (d is WNum.NaN || d is WNum.NegInf || (d is WNum.Fin && d.v.signum() < 0)) throw PgException("22013", "invalid preceding or following size in window function")
                    val up = (kind == K.FOLLOWING) != desc
                    return when {
                        cur == null -> null
                        cur is WNum.NaN -> WNum.NaN                              // NaN +- anything stays NaN: the frame holds the NaN rows
                        d is WNum.PosInf -> if (up) WNum.PosInf else WNum.NegInf   // an infinite offset reaches the end of the ordering on that side
                        cur is WNum.Fin && d is WNum.Fin -> WNum.Fin(if (up) cur.v + d.v else cur.v - d.v)
                        else -> cur                                              // an infinity moved by a finite offset is still that infinity
                    }
                }
                fun key(i: Int): WNum? = number(keys[i][0])
                fun firstAtLeast(t: WNum): Int = (0 until n).firstOrNull { i -> key(i)?.let { v -> if (desc) wcmp(v, t) <= 0 else wcmp(v, t) >= 0 } ?: false } ?: n
                fun lastAtMost(t: WNum): Int = (n - 1 downTo 0).firstOrNull { i -> key(i)?.let { v -> if (desc) wcmp(v, t) >= 0 else wcmp(v, t) <= 0 } ?: false } ?: -1
                lo = when (f.startKind) { K.UNBOUNDED_PRECEDING -> 0; K.CURRENT_ROW -> gStart[p]; K.UNBOUNDED_FOLLOWING -> n
                    else -> if (cur == null) gStart[p] else firstAtLeast(target(f.startKind, offsets.first, "starting")!!) }
                hi = when (f.endKind) { K.UNBOUNDED_FOLLOWING -> n - 1; K.CURRENT_ROW -> gEnd[p]; K.UNBOUNDED_PRECEDING -> -1
                    else -> if (cur == null) gEnd[p] else lastAtMost(target(f.endKind, offsets.second, "ending")!!) }
            }
        }
        if (lo < 0) lo = 0; if (hi > n - 1) hi = n - 1
        if (lo > hi) return emptyList()
        return (lo..hi).filter { k ->
            when (f.exclude) {
                com.sunbeamforce.lethe.sql.Expr.FrameExclude.NO_OTHERS -> true
                com.sunbeamforce.lethe.sql.Expr.FrameExclude.CURRENT_ROW -> k != p
                com.sunbeamforce.lethe.sql.Expr.FrameExclude.GROUP -> gIndex[k] != gIndex[p]
                com.sunbeamforce.lethe.sql.Expr.FrameExclude.TIES -> k == p || gIndex[k] != gIndex[p]
            }
        }
    }
}
