// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.SelectItem
import com.sunbeamforce.lethe.sql.TableRef

/** One column of an updatable view: where it lives in the base table's row ([index], -1 for a computed column that cannot be written). */
internal class ViewCol(val name: String, val type: PgType, val index: Int)

/** One view in a chain of views: its WHERE (bound in [scope], the names of what it selects from) and its CHECK OPTION. */
internal class ViewLevel(val where: Expr?, val scope: Scope, val check: String?)

/**
 * An automatically updatable view resolved down to its base table: INSERT, UPDATE and DELETE on the view run against [table], reading the view's column names through
 * [columns] and keeping only the rows the views' WHERE clauses select.
 */
internal class ViewTarget(val viewName: String, val table: Table, val columns: List<ViewCol>, val levels: List<ViewLevel>) {
    fun nameScope(alias: String?): Scope = Scope(columns.map { ScopeColumn(alias ?: viewName, it.name, it.type, it.index, hidden = it.index < 0) })

    /** The conjunction of the WHERE clauses of every view in the chain (null when none has one). */
    fun whereBound(a: Analyzer): Bound? {
        val bs = levels.mapNotNull { l -> l.where?.let { a.boolean(a.bind(it, l.scope)) } }
        return when (bs.size) { 0 -> null; 1 -> bs[0]; else -> BAnd(bs) }
    }

    /** The conditions a written row has to meet: all levels when the outer view says CASCADED, otherwise the levels that have a check option of their own. */
    fun checks(a: Analyzer): List<Bound> {
        val outer = levels.last().check
        return levels.filter { l -> l.where != null && (outer == "CASCADED" || l.check != null) }.map { l -> a.boolean(a.bind(l.where!!, l.scope)) }
    }
}

internal object UpdatableViews {
    private fun refuse(op: String, v: View, why: String): Nothing {
        val (verb, hint) = when (op) { "INSERT" -> "insert into view" to "inserting into the view"; "UPDATE" -> "update view" to "updating the view"; else -> "delete from view" to "deleting from the view" }
        throw PgException("55000", "cannot $verb \"${v.name}\"").withDetail(why).also { it.hint = "To enable $hint, provide an INSTEAD OF $op trigger or an unconditional ON $op DO INSTEAD rule." }
    }

    private fun usesSpecial(e: Expr): String? = when (e) {
        is Expr.Call -> if (e.over != null) "window" else if (Aggregates.isAggregate(e.name.name) || e.star || e.withinGroup) "aggregate" else if (e.name.name in setOf("generate_series", "unnest")) "srf" else e.args.firstNotNullOfOrNull(::usesSpecial)
        is Expr.Binary -> usesSpecial(e.left) ?: usesSpecial(e.right)
        is Expr.Cast -> usesSpecial(e.arg)
        else -> null
    }

    fun resolve(s: EngineSession, v: View, op: String): ViewTarget {
        val q = v.query
        if (q.distinct || q.distinctOn.isNotEmpty()) refuse(op, v, "Views containing DISTINCT are not automatically updatable.")
        if (q.groupBy.isNotEmpty()) refuse(op, v, "Views containing GROUP BY are not automatically updatable.")
        if (q.having != null) refuse(op, v, "Views containing HAVING are not automatically updatable.")
        if (q.setOp != null) refuse(op, v, "Views containing UNION, INTERSECT, or EXCEPT are not automatically updatable.")
        if (q.with.isNotEmpty()) refuse(op, v, "Views containing WITH are not automatically updatable.")
        if (q.limit != null || q.offset != null) refuse(op, v, "Views containing LIMIT or OFFSET are not automatically updatable.")
        for (i in q.items) if (i is SelectItem.Item) when (usesSpecial(i.expr)) {
            "aggregate" -> refuse(op, v, "Views that return aggregate functions are not automatically updatable.")
            "window" -> refuse(op, v, "Views that return window functions are not automatically updatable.")
            "srf" -> refuse(op, v, "Views that return set-returning functions are not automatically updatable.")
        }
        val from = q.from.singleOrNull() as? TableRef ?: refuse(op, v, "Views that do not select from a single table or view are not automatically updatable.")
        if (q.values != null) refuse(op, v, "Views that do not select from a single table or view are not automatically updatable.")
        val rel = v.bindings[from.name.schema to from.name.name] ?: s.relationOf(from.name)
        val alias = from.alias ?: rel.name
        val table: Table; val baseScope: Scope; val inner: List<ViewLevel>
        when (rel) {
            is Table -> { table = rel; baseScope = Queries.scopeOf(rel, alias); inner = emptyList() }
            is View -> { val t = resolve(s, rel, op); table = t.table; baseScope = Scope(t.nameScope(alias).columns); inner = t.levels }
            else -> refuse(op, v, "Views that do not select from a single table or view are not automatically updatable.")
        }
        val cols = ArrayList<ViewCol>()
        for (item in q.items) when (item) {
            is SelectItem.Star -> baseScope.columns.filter { !it.hidden && (item.qualifier == null || item.qualifier == it.qualifier) }.forEach { cols += ViewCol(it.name, it.type, it.index) }
            is SelectItem.Item -> {
                val e = item.expr
                val ref = (e as? Expr.ColumnRef)?.let { r -> try { baseScope.resolve(r.qualifier, r.name) } catch (x: PgException) { null } }
                val idx = ref?.index ?: -1
                cols += ViewCol(item.alias ?: (e as? Expr.ColumnRef)?.name ?: "?column?", ref?.type ?: Text, if (ref != null && !ref.hidden) idx else -1)
            }
        }
        // the view's own column names and types are the ones stored with it (aliases, column lists)
        val named = cols.mapIndexed { i, c -> v.columns.getOrNull(i)?.let { vc -> ViewCol(vc.name, vc.type, c.index) } ?: c }
        if (named.none { it.index >= 0 }) refuse(op, v, "Views that have no updatable columns are not automatically updatable.")
        return ViewTarget(v.name, table, named, inner + ViewLevel(q.where, baseScope, v.checkOption))
    }
}
