// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.TypeSupport
import com.sunbeamforce.lethe.sql.Expr

/**
 * Finds the row versions a `WHERE` clause can match through an equality index instead of reading the whole table: top-level `AND` conjuncts that compare every column
 * of an index (a non-partial, non-expression unique constraint, or a plain index) with a value that does not depend on the row (a constant, a parameter, an outer
 * column; `col = v` or `col IN (v1, v2, ...)`) name the candidates. The caller still applies the full `WHERE` and the snapshot's visibility to them, so the probe can
 * only narrow, never change, the answer. Unique indexes are preferred, then the index with more columns.
 */
internal object IndexProbe {
    private val NO_ROW = emptyArray<Any?>()
    private const val MAX_KEYS = 2_000

    private class Option(val columns: List<Int>, val unique: Boolean, val lookup: (List<Any?>) -> List<RowVersion>)

    /** A function giving the candidate versions for the current parameter values, or null at run time when the combination is too large to be worth it. */
    fun plan(t: Table, where: Expr?, a: Analyzer, scope: Scope): ((EvalContext) -> List<RowVersion>?)? {
        if (where == null) return null
        val options = ArrayList<Option>()
        for (c in t.constraints) if (c.keyExprs == null && c.where == null && c.columns.isNotEmpty()) options += Option(c.columns, true) { k -> c.index[k]?.let { l -> synchronized(l) { l.toList() } } ?: emptyList() }
        for ((name, cols) in t.plainIndexes) options += Option(cols, false) { k -> t.plainData[name]?.get(k)?.let { l -> synchronized(l) { l.toList() } } ?: emptyList() }
        if (options.isEmpty()) return null
        val alts = HashMap<Int, List<Bound>>()                // table column -> the values it may have (one for `=`, several for `IN`)
        for (c in conjuncts(where)) {
            when {
                c is Expr.Binary && c.op == "=" -> {
                    val (col, other) = sides(c.left, c.right, t, scope) ?: sides(c.right, c.left, t, scope) ?: continue
                    if (col !in alts) bind(other, t, col, a, scope)?.let { alts[col] = listOf(it) }
                }
                c is Expr.In && !c.negated && c.values.isNotEmpty() -> {
                    val (col, _) = sides(c.arg, c.values[0], t, scope) ?: continue
                    if (col in alts || !c.values.all { stable(it, scope) }) continue
                    val bs = c.values.map { bind(it, t, col, a, scope) ?: return@map null }
                    if (bs.none { it == null }) alts[col] = bs.filterNotNull()
                }
            }
        }
        val best = options.filter { o -> o.columns.all { it in alts } }.maxWithOrNull(compareBy<Option>({ it.unique }, { it.columns.size })) ?: return null
        val perColumn = best.columns.map { alts.getValue(it) }
        return { ctx ->
            val values = perColumn.map { bs -> bs.map { it.eval(NO_ROW, ctx) }.filter { it != null }.distinctBy { TypeSupport.key(it) } }     // `= NULL` matches nothing
            if (values.any { it.isEmpty() }) emptyList()
            else if (values.fold(1L) { n, v -> n * v.size } > MAX_KEYS) null
            else {
                var keys: List<List<Any?>> = listOf(emptyList())
                for (vs in values) keys = keys.flatMap { k -> vs.map { v -> k + TypeSupport.key(v) } }
                val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RowVersion, Boolean>())
                keys.flatMap { best.lookup(it) }.filter { seen.add(it) }
            }
        }
    }

    /** The best equality index of [t] whose columns are all among [columns] (unique first, then more columns): its columns and a function from key to candidate versions. */
    fun indexFor(t: Table, columns: Set<Int>): Pair<List<Int>, (List<Any?>) -> List<RowVersion>>? {
        var best: Triple<List<Int>, Boolean, (List<Any?>) -> List<RowVersion>>? = null
        fun consider(cols: List<Int>, unique: Boolean, lookup: (List<Any?>) -> List<RowVersion>) {
            if (cols.isEmpty() || !columns.containsAll(cols)) return
            val b = best
            if (b == null || (unique && !b.second) || (unique == b.second && cols.size > b.first.size)) best = Triple(cols, unique, lookup)
        }
        for (c in t.constraints) if (c.keyExprs == null && c.where == null) consider(c.columns, true) { k -> c.index[k]?.let { l -> synchronized(l) { l.toList() } } ?: emptyList() }
        for ((name, cols) in t.plainIndexes) consider(cols, false) { k -> t.plainData[name]?.get(k)?.let { l -> synchronized(l) { l.toList() } } ?: emptyList() }
        return best?.let { it.first to it.third }
    }

    /** [other] as a value of [t]'s column [col] (implicit conversions only), or null when it is not comparable that way: the probe is then simply not used. */
    private fun bind(other: Expr, t: Table, col: Int, a: Analyzer, scope: Scope): Bound? =
        try { a.coerce(a.bind(other, scope), t.columns[col].type) } catch (e: PgException) { null }

    private fun conjuncts(e: Expr): List<Expr> = if (e is Expr.And) e.args.flatMap(::conjuncts) else listOf(e)

    /** (column of [t], the other side) when [col] is a column of [t] at this query level and [other] has a value independent of the current row. */
    private fun sides(col: Expr, other: Expr, t: Table, scope: Scope): Pair<Int, Expr>? {
        if (col !is Expr.ColumnRef || !stable(other, scope)) return null
        val (level, c) = try { scope.resolveOuter(col.qualifier, col.name) } catch (e: PgException) { return null }
        return if (level == 0 && c.index in t.columns.indices && !c.hidden) c.index to other else null
    }

    /** A value that is the same for every row: constants, parameters, columns of an enclosing query, and simple operations on them (never function calls, which may be volatile). */
    private fun stable(e: Expr, scope: Scope): Boolean = when (e) {
        is Expr.Const, is Expr.Param -> true
        is Expr.Cast -> stable(e.arg, scope)
        is Expr.Unary -> stable(e.arg, scope)
        is Expr.ColumnRef -> try { scope.resolveOuter(e.qualifier, e.name).first > 0 } catch (x: PgException) { false }
        else -> false
    }
}
