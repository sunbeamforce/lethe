// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.SelectItem
import com.sunbeamforce.lethe.sql.TableRef
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * `NOT EXISTS` over two plain tables printed as a `Hash Anti Join` (plan M7c, stage H3a-narrow). The row estimate and the cost follow the rules
 * measured on PostgreSQL 16 (`docs/compat/join-estimates.md`); everything the rules do not cover exactly is refused by name, so a plan is
 * printed only when it is the one the server prints.
 */
internal class AntiJoin(
    private val s: EngineSession,
    private val costs: Costs,
    private val relation: (Table) -> Pair<Double, Double>,
) {
    /** The planner settings the cost depends on. */
    class Costs(val seqPage: Double, val cpuTuple: Double, val cpuOperator: Double, val hashJoinEnabled: Boolean, val others: Boolean)

    /** What the query asks, once its shape has been checked. */
    private class Shape(val outer: Table, val outerLabel: String, val inner: Table, val innerLabel: String, val outerKey: Column, val innerKey: Column)

    /** The plan of [q] when it is a `select * from o where not exists (select 1 from i where i.k = o.k)`, null when it is some other query. */
    fun plan(q: S.Select): Planner.Node? {
        val shape = shapeOf(q) ?: return null
        return build(shape)
    }

    private fun refuse(what: String): Nothing = throw PgException("0A000", "EXPLAIN of a NOT EXISTS join $what is not supported yet")

    private fun shapeOf(q: S.Select): Shape? {
        val not = q.where as? Expr.Not ?: return null
        val sub = not.arg as? Expr.SubQuery ?: return null
        if (sub.kind != Expr.SubQuery.Kind.EXISTS) return null
        if (q.items.singleOrNull() !is SelectItem.Star || (q.items.single() as SelectItem.Star).qualifier != null) return null
        if (q.from.size != 1 || q.with.isNotEmpty() || q.groupBy.isNotEmpty() || q.orderBy.isNotEmpty() || q.limit != null || q.offset != null ||
            q.distinct || q.having != null || q.setOp != null || q.locking.isNotEmpty()
        ) return null
        val outerRef = q.from.single() as? TableRef ?: return null
        val inner = sub.query
        if (inner.from.size != 1 || inner.with.isNotEmpty() || inner.groupBy.isNotEmpty() || inner.orderBy.isNotEmpty() || inner.limit != null ||
            inner.offset != null || inner.distinct || inner.having != null || inner.setOp != null || inner.locking.isNotEmpty()
        ) return null
        val innerRef = inner.from.single() as? TableRef ?: return null
        val condition = inner.where as? Expr.Binary ?: return null
        if (condition.op != "=") return null
        val outerTable = runCatching { s.relationOf(outerRef.name) }.getOrNull() as? Table ?: return null
        val innerTable = runCatching { s.relationOf(innerRef.name) }.getOrNull() as? Table ?: return null
        val outerLabel = outerRef.alias ?: outerTable.name
        val innerLabel = innerRef.alias ?: innerTable.name
        val left = condition.left as? Expr.ColumnRef ?: return null
        val right = condition.right as? Expr.ColumnRef ?: return null
        fun side(ref: Expr.ColumnRef): Pair<Boolean, Column>? {
            val inInner = innerTable.columns.firstOrNull { it.name == ref.name }
            val inOuter = outerTable.columns.firstOrNull { it.name == ref.name }
            return when (ref.qualifier) {
                innerLabel -> inInner?.let { false to it }
                outerLabel -> inOuter?.let { true to it }
                null -> if (inInner != null) false to inInner else inOuter?.let { true to it }
                else -> null
            }
        }
        val a = side(left) ?: return null
        val b = side(right) ?: return null
        if (a.first == b.first) return null
        val (outerKey, innerKey) = if (a.first) a.second to b.second else b.second to a.second
        return Shape(outerTable, outerLabel, innerTable, innerLabel, outerKey, innerKey)
    }

    private fun width(table: Table, column: Column) = table.stats[column.name]?.avgWidth ?: if (column.type.typlen > 0) column.type.typlen else 32

    private fun build(shape: Shape): Planner.Node {
        if (s.engine.version.major !in 16..18) refuse("under this PostgreSQL version")
        if (!costs.hashJoinEnabled || costs.others) refuse("with join methods switched off")
        val outer = shape.outer
        val inner = shape.inner
        for (t in listOf(outer, inner)) {
            val special = isTempSchema(t.schema) || t.rowSecurity || t.policies.isNotEmpty() || t.foreignServer != null
            if (special) refuse("over a temporary table or one with row security")
            val tree = t.partitionKey != null || t.partitionParent != null || t.inheritChildren.isNotEmpty() ||
                t.inheritParents.isNotEmpty() || t.matviewQuery != null
            if (tree) refuse("over a partitioned or inherited table")
            if (t.stats.isEmpty() || t.relTuples < 0f) refuse("over a table that was not analysed")
            if (t.relTuples > SAMPLED_ROWS) refuse("over a table of more than $SAMPLED_ROWS rows")
        }
        if (shape.outerKey.type.oid != shape.innerKey.type.oid) refuse("on keys of different types")
        val so = outer.stats[shape.outerKey.name] ?: refuse("without statistics for the outer key")
        val si = inner.stats[shape.innerKey.name] ?: refuse("without statistics for the inner key")
        val (opages, orows) = relation(outer)
        val (ipages, irows) = relation(inner)
        if (so.nullFrac > 0f) refuse("on an outer key with nulls")
        if (hasIndexOn(inner, inner.columnIndex(shape.innerKey.name))) refuse("on an inner key with an index")
        val ndOuter = distinct(so.nDistinct, orows)
        val ndInner = distinct(si.nDistinct, irows)
        if (si.nDistinct == -1f || ndInner >= irows) refuse("on a unique inner key")
        val estimate = estimate(orows, irows, so, si, ndOuter, ndInner)
        // the arithmetic of the server's cost, in its order
        val cpuOp = costs.cpuOperator
        val cpuTuple = costs.cpuTuple
        val innerScan = ipages * costs.seqPage + irows * cpuTuple
        val startup = ipages * costs.seqPage + irows * cpuTuple + (cpuOp + cpuTuple) * irows
        val matchedRows = Math.rint(orows * estimate.matched)
        val unmatchedRows = orows - matchedRows
        val outRows = Math.rint(orows - orows * estimate.matched)
        val ratioJoin = irows * estimate.bucketFraction * 2.0 / (estimate.matchCountJoin + 1.0)
        val ratioAvg = irows * estimate.bucketFraction * 2.0 / (irows / maxOf(ndInner, 1.0) + 1.0)
        if (isTie(ratioJoin) || isTie(ratioAvg) || Math.rint(ratioJoin) != Math.rint(ratioAvg)) refuse("whose matches per row sit on a rounding boundary")
        if (isTie(orows * estimate.matched)) refuse("whose matched rows sit on a rounding boundary")
        val scan = 0.5 * maxOf(1.0, Math.rint(ratioJoin))
        val total = startup + opages * costs.seqPage + cpuTuple * orows + cpuOp * orows +
            cpuOp * (scan * matchedRows + 0.05 * unmatchedRows) + cpuTuple * outRows
        if (nearPrintingBoundary(total)) refuse("whose cost sits on a rounding boundary")
        if (estimate.saturated) refuse("whose estimate matches every row without a common value to support it")
        // the Hash Right Anti Join the server prefers for a small outer side is only approximated: it is used to reject close calls
        val rightStartup = opages * costs.seqPage + orows * cpuTuple + (cpuOp + cpuTuple) * orows
        val rightTotal = rightStartup + ipages * costs.seqPage + irows * cpuTuple + cpuOp * irows +
            irows * (0.00125 + 0.01 * orows / maxOf(ndInner, 1.0)) + cpuTuple * outRows
        if (orows <= RIGHT_FORM_ROWS || total > RIGHT_MARGIN * rightTotal) refuse("that the server may plan with a hashed outer side")
        val outRowsClamped = if (outRows <= 1.0) 1L else outRows.toLong()
        val outerWidth = outer.columns.sumOf { width(outer, it) }
        val innerWidth = width(inner, shape.innerKey)
        val outerLabel = if (shape.outerLabel == outer.name) outer.name else "${outer.name} ${shape.outerLabel}"
        val innerLabel = if (shape.innerLabel == inner.name) inner.name else "${inner.name} ${shape.innerLabel}"
        val outerScanNode = Planner.Node("Seq Scan on $outerLabel", 0.0, opages * costs.seqPage + orows * cpuTuple, clampRows(orows), outerWidth)
        val innerScanNode = Planner.Node("Seq Scan on $innerLabel", 0.0, innerScan, clampRows(irows), innerWidth)
        val hash = Planner.Node("Hash", innerScan, innerScan, clampRows(irows), innerWidth, emptyList(), listOf(innerScanNode))
        val cond = "Hash Cond: (${shape.outerLabel}.${shape.outerKey.name} = ${shape.innerLabel}.${shape.innerKey.name})"
        return Planner.Node("Hash Anti Join", startup, total, outRowsClamped, outerWidth, listOf(cond), listOf(outerScanNode, hash))
    }

    private fun clampRows(r: Double): Long = if (r <= 1.0) 1L else Math.rint(r).toLong()

    private fun distinct(stored: Float, rows: Double): Double = if (stored < 0f) -stored.toDouble() * rows else stored.toDouble()

    private fun isTie(x: Double) = Math.abs((x - Math.floor(x)) - 0.5) < 1e-3

    /** A total whose printed hundredths could fall either way (within 0.08 of a hundredth of the boundary). */
    private fun nearPrintingBoundary(total: Double): Boolean {
        val fraction = (total * 100.0) - Math.floor(total * 100.0)
        return Math.abs(fraction - 0.5) < 0.08
    }

    private fun hasIndexOn(t: Table, column: Int): Boolean =
        t.constraints.any { it.columns.contains(column) } || t.plainIndexes.values.any { it.contains(column) } || t.exclusions.isNotEmpty()

    private class Estimate(val matched: Double, val bucketFraction: Double, val matchCountJoin: Double, val saturated: Boolean)

    /** The fraction of outer rows with a partner, the biggest bucket of the inner key and the inner rows per matched outer row. */
    private fun estimate(orows: Double, irows: Double, so: ColumnStats, si: ColumnStats, ndOuter: Double, ndInner: Double): Estimate {
        val innerLists = si.mcvValues.zip(si.mcvFreqs)
        val outerLists = so.mcvValues.zip(so.mcvFreqs)
        var matched = 0.0
        var matchedCount = 0
        var matchProduct = 0.0
        if (innerLists.isNotEmpty()) {
            val inner = innerLists.toMap()
            for ((v, f) in outerLists) {
                val g = inner[v] ?: continue
                matched += f.toDouble()
                matchedCount++
                matchProduct += f.toDouble() * g.toDouble()
            }
        } else if (outerLists.isNotEmpty()) {
            val share = minOf(1.0, ndInner / outerLists.size)
            matched = outerLists.sumOf { it.second.toDouble() } * share
            matchedCount = minOf(outerLists.size, ndInner.toInt())
        }
        val rest = 1.0 - so.nullFrac.toDouble() - matched
        var fraction = matched
        var saturated = false
        if (ndOuter - matchedCount > 0) {
            val share = (ndInner - matchedCount) / (ndOuter - matchedCount)
            if (share > 1.0 && matchedCount == 0) saturated = true
            fraction += rest * maxOf(0.0, minOf(1.0, share))
        } else if (ndInner >= matchedCount) {
            fraction += rest
        }
        val bucket = if (si.mcvFreqs.isNotEmpty()) si.mcvFreqs.maxOf { it.toDouble() } else 1.0 / maxOf(ndInner, 1.0)
        val matchedRows = orows * fraction
        val joinRows = orows * irows * joinSelectivity(so, si, ndOuter, ndInner, matchProduct)
        val matchCount = if (matchedRows > 0.0) joinRows / matchedRows else irows / maxOf(ndInner, 1.0)
        return Estimate(fraction, bucket, matchCount, saturated)
    }

    /** The selectivity of the plain equality between the two keys (matching common values, then the distinct counts of what is left). */
    private fun joinSelectivity(so: ColumnStats, si: ColumnStats, ndOuter: Double, ndInner: Double, matchProduct: Double): Double {
        val outerLists = so.mcvValues.zip(so.mcvFreqs)
        val innerLists = si.mcvValues.zip(si.mcvFreqs).toMap()
        var matchedFreqOuter = 0.0
        var matchedFreqInner = 0.0
        var matches = 0
        for ((v, f) in outerLists) {
            val g = innerLists[v] ?: continue
            matchedFreqOuter += f.toDouble()
            matchedFreqInner += g.toDouble()
            matches++
        }
        val commonOuter = outerLists.sumOf { it.second.toDouble() }
        val commonInner = si.mcvFreqs.sumOf { it.toDouble() }
        val unmatchedOuter = commonOuter - matchedFreqOuter
        val unmatchedInner = commonInner - matchedFreqInner
        val otherOuter = 1.0 - so.nullFrac.toDouble() - commonOuter
        val otherInner = 1.0 - si.nullFrac.toDouble() - commonInner
        val outerExtra = ndOuter - outerLists.size
        val innerExtra = ndInner - si.mcvValues.size
        val total1 = matchProduct + (if (innerExtra > 0.5) unmatchedOuter * otherInner / innerExtra else 0.0)
        val total2 = matchProduct + (if (outerExtra > 0.5) unmatchedInner * otherOuter / outerExtra else 0.0)
        var selectivity = total1 + total2 - matchProduct
        if (outerExtra > 0.5 && innerExtra > 0.5) selectivity += otherOuter * otherInner / maxOf(outerExtra, innerExtra)
        return selectivity
    }

    private companion object {
        const val SAMPLED_ROWS = 30000
        const val RIGHT_FORM_ROWS = 130.0
        const val RIGHT_MARGIN = 0.6
    }
}
