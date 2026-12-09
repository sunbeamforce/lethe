// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** `ts_rank` and `ts_rank_cd`: the density formulas of PostgreSQL's text search ranking, with its weights and normalization flags. */
internal object TextRank {
    private val defaultWeights = floatArrayOf(0.1f, 0.2f, 0.4f, 1.0f)          // D, C, B, A

    private fun wordDistance(d: Int): Double = if (d > 100) 1e-30 else 1.0 / (1.005 + 0.05 * Math.exp(d.toFloat() / 1.5 - 2))

    /** For each operand of the query, the positions (with weights) where it occurs in the document. */
    private fun entries(v: TsVectorValue, items: List<TsNode.Val>): List<List<TsPos>> = items.map { it ->
        val ls = if (it.prefix) v.lexemes.filter { l -> l.text.startsWith(it.text) } else v.lexemes.filter { l -> l.text == it.text }
        ls.flatMap { l -> if (l.positions.isEmpty()) listOf(TsPos(0, 0)) else l.positions }.filter { p -> it.weights == 0 || (it.weights shr p.weight) and 1 == 1 }.sortedBy { p -> p.pos }
    }

    private fun docLength(v: TsVectorValue): Int = v.lexemes.sumOf { if (it.positions.isEmpty()) 1 else it.positions.size }

    private fun normalize(v: TsVectorValue, value: Double, flags: Int, cd: Boolean): Double {
        var r = value
        if (flags and 1 != 0 && v.lexemes.isNotEmpty()) r = if (cd) r / Math.log((docLength(v) + 1).toDouble()) else r / (Math.log((docLength(v) + 1).toDouble()) / Math.log(2.0))
        if (flags and 2 != 0 && v.lexemes.isNotEmpty()) r /= docLength(v).toDouble()
        if (flags and 8 != 0 && v.lexemes.isNotEmpty()) r /= v.lexemes.size.toDouble()
        if (flags and 16 != 0 && v.lexemes.isNotEmpty()) r /= Math.log((v.lexemes.size + 1).toDouble())
        if (flags and 32 != 0) r /= (r + 1)
        return r
    }

    fun rank(v: TsVectorValue, q: TsQueryValue, w: FloatArray, flags: Int): Float {
        val root = q.root
        if (v.lexemes.isEmpty() || root == null) return 0f
        val items = TextSearch.operands(root).distinct()
        val pos = entries(v, items)
        val andLike = root is TsNode.And || root is TsNode.Phrase
        var res: Double
        if (andLike && items.size >= 2) {
            res = -1.0
            for (a in items.indices) for (b in a + 1 until items.size) for (p1 in pos[a]) for (p2 in pos[b]) {
                val d = Math.abs(p1.pos - p2.pos)
                if (d != 0) {
                    val cur = Math.sqrt(w[p1.weight].toDouble() * w[p2.weight].toDouble() * wordDistance(d))
                    res = if (res < 0) cur else 1.0 - (1.0 - res) * (1.0 - cur)
                }
            }
            if (res < 0) res = 1e-20
        } else {
            res = 0.0
            for (ps in pos) {
                if (ps.isEmpty()) continue
                var resj = 0.0; var wjm = -1.0; var jm = 0
                ps.forEachIndexed { j, p -> val wp = w[p.weight].toDouble(); resj += wp / ((j + 1) * (j + 1)); if (wp > wjm) { wjm = wp; jm = j } }
                res += (wjm + resj - wjm / ((jm + 1) * (jm + 1))) / 1.64493406685
            }
            if (items.isNotEmpty()) res /= items.size
        }
        return normalize(v, res, flags, false).toFloat()
    }

    private class Entry(val pos: Int, val weight: Int, val item: Int)

    fun rankCd(v: TsVectorValue, q: TsQueryValue, w: FloatArray, flags: Int): Float {
        val root = q.root
        if (v.lexemes.isEmpty() || root == null) return 0f
        val items = TextSearch.operands(root).distinct()
        val pos = entries(v, items)
        val doc = pos.flatMapIndexed { i, ps -> ps.map { Entry(it.pos, it.weight, i) } }.sortedWith(compareBy({ it.pos }, { it.item }))
        if (doc.isEmpty()) return 0f
        fun satisfied(from: Int, to: Int): Boolean {
            val sub = TsVector.build(doc.subList(from, to + 1).map { e -> TsLexeme(items[e.item].text, listOf(TsPos(e.pos, e.weight))) })
            val q2 = TsQueryValue(rewrite(root, items))
            return TextSearch.matches(sub, q2)
        }
        var wdoc = 0.0; var start = 0
        while (start < doc.size) {
            var end = start
            while (end < doc.size && !satisfied(start, end)) end++
            if (end >= doc.size) break
            // the cover is entries begin..end: the largest begin that still satisfies the query
            var begin = end; while (begin > start && !satisfied(begin, end)) begin--
            var inv = 0.0
            for (k in begin..end) inv += 1.0 / w[doc[k].weight]
            val cpos = (end - begin + 1) / inv
            var noise = (doc[end].pos - doc[begin].pos) - (end - begin)
            if (noise < 0) noise = (end - begin) / 2
            wdoc += cpos / (1 + noise)
            start = begin + 1
        }
        return normalize(v, wdoc, flags, true).toFloat()
    }

    /** The query with every operand turned into the exact lexeme the document's entries carry (so prefix operands match their expansions). */
    private fun rewrite(n: TsNode, items: List<TsNode.Val>): TsNode = when (n) {
        is TsNode.Val -> TsNode.Val(items[items.indexOf(n)].text)
        is TsNode.Not -> TsNode.Not(rewrite(n.arg, items))
        is TsNode.And -> TsNode.And(rewrite(n.left, items), rewrite(n.right, items))
        is TsNode.Or -> TsNode.Or(rewrite(n.left, items), rewrite(n.right, items))
        is TsNode.Phrase -> TsNode.Phrase(rewrite(n.left, items), rewrite(n.right, items), n.distance)
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        val cd = name == "ts_rank_cd"
        fun fn(weighted: Boolean): Bound? {
            val base = if (weighted) 1 else 0
            val n = args.size - base
            if (n !in 2..3) return null
            val wB = if (weighted) listOf(args[0].let { if (it.type === UnknownType) a.coerce(it, ArrayType(Float4)) else it }) else emptyList()
            val parts = wB + listOf(a.coerce(args[base], TsVectorType), a.coerce(args[base + 1], TsQueryType)) + (if (n == 3) listOf(a.coerce(args[base + 2], Int4)) else emptyList())
            return BCall(Float4, parts, true, name) { v, _ ->
                val w = if (weighted) (v[0] as List<*>).also { if (it.size < 4) throw PgException("22000", "array of weight is too short") }.map { x ->
                    val f = when (x) { null -> throw PgException("22004", "array of weight must not contain nulls"); is Float -> x; is Double -> x.toFloat(); is Number -> x.toFloat(); is PgNumeric.Finite -> x.value.toFloat(); else -> throw PgException("22000", "invalid weight") }
                    if (f < 0f || f > 1f) throw PgException("22000", "weight out of range"); f }.let { l -> floatArrayOf(l[0], l[1], l[2], l[3]) } else defaultWeights
                val flags = if (n == 3) v[base + 2] as Int else 0
                if (cd) rankCd(v[base] as TsVectorValue, v[base + 1] as TsQueryValue, w, flags) else rank(v[base] as TsVectorValue, v[base + 1] as TsQueryValue, w, flags)
            }
        }
        val weighted = args.firstOrNull()?.type.let { it is ArrayType || (it === UnknownType && args.getOrNull(1)?.type === TsVectorType) }
        return fn(weighted)
    }
}
