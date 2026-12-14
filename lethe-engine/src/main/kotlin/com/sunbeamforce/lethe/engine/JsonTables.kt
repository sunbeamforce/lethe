// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.JsonTableColumn
import com.sunbeamforce.lethe.sql.JsonTableRef

/**
 * `JSON_TABLE` in FROM (PostgreSQL 17): the row path selects the items that become rows; every column reads its own path from the row's item with the semantics of
 * `JSON_VALUE`, `JSON_QUERY` or `JSON_EXISTS` (the same code runs), `FOR ORDINALITY` counts the rows, and `NESTED PATH` adds rows below the one that holds it.
 * Nested paths that are siblings are unioned, each with NULL in the columns of the others; a nested path that finds nothing keeps the outer row.
 */
internal object JsonTables {
    private class Node(val path: Bound?, val leaves: List<Leaf>, val nested: List<Node>, val first: Int, val width: Int)
    private class Leaf(val index: Int, val ordinality: Boolean, val bound: Bound?)

    fun plan(item: JsonTableRef, a: Analyzer, outer: Scope?): Queries.FromPlan {
        val argScope = if (outer == null) Scope.EMPTY else Scope.EMPTY.withParent(outer)
        val ctxBound = a.bind(item.context, argScope).let { b ->
            when { b.type === Jsonb -> b; b.type === JsonType || b.type === UnknownType || TypeSupport.isTextLike(b.type) -> a.cast(b, Jsonb)
                else -> throw PgException(SqlState.CANNOT_COERCE, "cannot cast type ${TypeSupport.display(b.type)} to jsonb") }
        }
        val rootPath = a.coerce(a.bind(item.path, argScope), JsonPathType)
        val passing = item.passing.map { (n, e) -> n to a.bind(e, argScope).let { b -> if (b.type === UnknownType) a.coerce(b, Text) else b } }
        // every column Bound reads the row item from slot 0 and the PASSING values from the slots after it
        val itemSlot = BColumn(0, Jsonb, "item")
        val passArgs = passing.flatMapIndexed { i, (n, b) -> listOf(BConst(n, Text), BColumn(1 + i, b.type, n) as Bound) }
        val outNames = ArrayList<String>(); val outTypes = ArrayList<PgType>()

        fun build(path: Bound?, columns: List<JsonTableColumn>): Node {
            val first = outNames.size
            val leaves = ArrayList<Leaf>(); val nested = ArrayList<Node>()
            for (c in columns) when (c) {
                is JsonTableColumn.Ordinality -> { leaves += Leaf(outNames.size, true, null); outNames += c.name; outTypes += Int4 }
                is JsonTableColumn.Value -> {
                    val type = TypeSupport.unwrap(TypeSupport.resolve(c.type))
                    // the path stays an untyped literal: the function reads it as a jsonpath
                    val pathText: Bound = c.path?.let { a.bind(it, argScope) } ?: BConst("$." + c.name, UnknownType, untyped = true)
                    val kind = if (c.kind == 'V' && (type === Jsonb || type === JsonType)) "QUERY" else when (c.kind) { 'E' -> "EXISTS"; 'Q' -> "QUERY"; else -> "VALUE" }
                    val fname = "lethe_jf_${kind}_${c.onEmpty}_${c.onError}_${c.wrapper}_${if (c.quotes == 'O') "O" else "K"}"
                    val args = listOf(itemSlot, pathText, BConst(null, type), c.emptyDefault?.let { a.bind(it, argScope) } ?: BConst(null, Text), c.errorDefault?.let { a.bind(it, argScope) } ?: BConst(null, Text)) + passArgs
                    leaves += Leaf(outNames.size, false, JsonOps.call(a, fname, args)); outNames += c.name; outTypes += type
                }
                is JsonTableColumn.Nested -> nested += build(a.coerce(a.bind(c.path, argScope), JsonPathType), c.columns)
            }
            return Node(path, leaves, nested, first, outNames.size - first)
        }
        val root = build(null, item.columns)
        if (outNames.groupBy { it }.any { it.value.size > 1 }) throw PgException("42712", "duplicate JSON_TABLE column or path name: ${outNames.groupBy { it }.filter { it.value.size > 1 }.keys.first()}")
        val names = outNames.mapIndexed { i, n -> item.columnAliases.getOrNull(i) ?: n }
        val scope = Scope(names.indices.map { ScopeColumn(item.alias ?: "json_table", names[it], outTypes[it], it) })
        val width = names.size

        return Queries.FromPlan(scope) { ctx, _ ->
            val ctxValue = ctxBound.eval(emptyArray(), ctx) as JsonbValue? ?: return@FromPlan emptyList()
            val pathValue = rootPath.eval(emptyArray(), ctx) as JsonPathValue? ?: return@FromPlan emptyList()
            val passVals = passing.map { (_, b) -> b.eval(emptyArray(), ctx) }
            val vars = if (passing.isEmpty()) null else Json.Obj(LinkedHashMap<String, Json>().also { m -> passing.forEachIndexed { i, (n, b) -> m[n] = JsonOps.toJson(passVals[i], b.type, ctx.env.session) } })
            fun items(target: Json, path: JsonPathValue): List<Json> = try { JsonPaths.query(target, path, vars, false) } catch (e: PgException) {
                if (item.onError == 'E' || e.sqlState == SqlState.UNDEFINED_OBJECT) throw e
                emptyList()
            }
            fun expand(node: Node, target: Json, ordinal: Int): List<Array<Any?>> {
                ctx.env.tick()
                val base = arrayOfNulls<Any?>(width)
                val slots = arrayOfNulls<Any?>(1 + passVals.size); slots[0] = JsonbValue(Jsonb.normalize(target)); passVals.forEachIndexed { i, v -> slots[1 + i] = v }
                for (leaf in node.leaves) base[leaf.index] = if (leaf.ordinality) ordinal else leaf.bound!!.eval(slots, ctx)
                if (node.nested.isEmpty()) return listOf(base)
                val out = ArrayList<Array<Any?>>()
                for (child in node.nested) {
                    val childPath = child.path!!.eval(emptyArray(), ctx) as JsonPathValue? ?: continue
                    items(target, childPath).forEachIndexed { j, ci ->
                        for (row in expand(child, ci, j + 1)) {
                            val merged = base.copyOf()
                            for (k in child.first until child.first + child.width) merged[k] = row[k]
                            out += merged
                        }
                    }
                }
                return out.ifEmpty { listOf(base) }
            }
            items(ctxValue.json, pathValue).flatMapIndexed { i, target -> expand(root, target, i + 1) }
        }
    }
}
