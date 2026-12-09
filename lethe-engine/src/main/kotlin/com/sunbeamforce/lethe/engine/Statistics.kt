// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** What `ANALYZE` keeps for one column (`pg_stats`): see the documentation of that view. */
internal class ColumnStats(
    val nullFrac: Float, val avgWidth: Int, val nDistinct: Float,
    val mcvValues: List<Any?>, val mcvFreqs: List<Float>, val histogram: List<Any?>, val correlation: Float?,
)

/**
 * `ANALYZE` for a table small enough to be read whole (PostgreSQL samples 30,000 rows with the default statistics target, so below that its numbers are exact):
 * null fraction, average width, distinct count (a negative value is a fraction of the row count), most common values and their frequencies, histogram bounds
 * of the rest, and the correlation between value order and row order. The rules are those of the `pg_stats` documentation, checked against the server's output.
 */
internal object Statistics {
    private const val TARGET = 100

    fun analyze(t: Table, rows: List<Array<Any?>>): Map<String, ColumnStats> {
        val out = LinkedHashMap<String, ColumnStats>()
        if (rows.isEmpty()) return out          // an empty table has no statistics
        for ((ci, col) in t.columns.withIndex()) out[col.name] = column(col, rows.map { it[ci] })
        return out
    }

    private class Entry(val v: Any, val tupno: Int)

    private fun width(col: Column, v: Any?): Int {
        if (v == null) return 0
        if (col.type.typlen > 0) return col.type.typlen
        val n = TupleSizer.dataLength(col.type, v)
        return if (n + 1 <= 127) n + 1 else n + 4
    }

    private fun column(col: Column, all: List<Any?>): ColumnStats {
        val total = all.size
        if (total == 0) return ColumnStats(0f, 0, 0f, emptyList(), emptyList(), emptyList(), null)
        val nonNull = all.filterNotNull()
        val nulls = total - nonNull.size
        val nullFrac = nulls.toFloat() / total
        val avgWidth = if (nonNull.isEmpty()) 0 else (all.sumOf { width(col, it).toLong() }.toDouble() / nonNull.size).toInt()          // the server truncates the average
        if (nonNull.isEmpty()) return ColumnStats(1f, 0, 0f, emptyList(), emptyList(), emptyList(), null)
        val entries = nonNull.mapIndexed { i, v -> Entry(v, i) }
        val sorted = try { entries.sortedWith { a, b -> val c = TypeSupport.compare(a.v, b.v); if (c != 0) c else a.tupno.compareTo(b.tupno) } }
                     catch (e: Exception) { return ColumnStats(nullFrac, avgWidth, -1f, emptyList(), emptyList(), emptyList(), null) }
        // runs of equal values
        class Run(val v: Any, var count: Int)
        val runs = ArrayList<Run>()
        for (e in sorted) { val last = runs.lastOrNull(); if (last != null && TypeSupport.compare(last.v, e.v) == 0) last.count++ else runs += Run(e.v, 1) }
        val n = nonNull.size
        val ndistinct = runs.size
        val nmultiple = runs.count { it.count > 1 }
        val f1 = ndistinct - nmultiple
        var stadistinct: Double = when {
            nmultiple == 0 -> -1.0
            nmultiple == ndistinct -> ndistinct.toDouble()
            else -> { val numer = n.toDouble() * ndistinct; val denom = (n - f1).toDouble() + f1.toDouble() * n / total.coerceAtLeast(1); (numer / denom).coerceIn(ndistinct.toDouble(), total.toDouble()) }
        }
        if (stadistinct > 0.1 * total) stadistinct = -(stadistinct / total)          // many distinct values: stored as a fraction of the rows
        // most common values: those seen more than once, unless every distinct value fits
        var numMcv = TARGET
        val candidates = runs.filter { it.count > 1 }.sortedWith(compareByDescending<Run> { it.count })
        val mcv: List<Run>
        if (ndistinct <= numMcv && stadistinct > 0) mcv = runs.sortedByDescending { it.count }.take(ndistinct)
        else {
            var k = minOf(numMcv, candidates.size)
            var sumcount = candidates.take(k).sumOf { it.count.toDouble() }
            while (k > 0) {
                var selec = 1.0 - sumcount / n - nullFrac.toDouble()
                selec = selec.coerceIn(0.0, 1.0)
                val otherdistinct = (if (stadistinct > 0) stadistinct else -stadistinct * total) - (k - 1)
                if (otherdistinct > 1) selec /= otherdistinct
                val count = candidates[k - 1].count
                if (count > selec * n) break
                sumcount -= count; k--
            }
            mcv = candidates.take(k)
        }
        val mcvSet = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Run, Boolean>()).also { it.addAll(mcv) }
        // histogram over what is left (rows of values that are not MCVs), by distinct count
        val rest = ArrayList<Any>(); for (r in runs) if (r !in mcvSet) repeat(r.count) { rest += r.v }
        var numHist = ndistinct - mcv.size
        if (numHist > TARGET) numHist = TARGET + 1
        val hist = if (numHist >= 2) List(numHist) { i -> rest[(i.toLong() * (rest.size - 1) / (numHist - 1)).toInt()] } else emptyList()
        // correlation between value order and row order (only when a histogram was built)
        var corr: Float? = null
        if (n > 1) {
            var xy = 0.0
            for ((i, e) in sorted.withIndex()) xy += i.toDouble() * e.tupno
            val xsum = n.toDouble() * (n - 1) / 2; val x2sum = (n - 1).toDouble() * n * (2.0 * n - 1) / 6
            corr = ((n * xy - xsum * xsum) / (n * x2sum - xsum * xsum)).toFloat()
        }
        return ColumnStats(nullFrac, avgWidth, stadistinct.toFloat(), mcv.map { it.v }, mcv.map { (it.count.toDouble() / total).toFloat() }, hist, corr)
    }
}
