// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.HeapLayout
import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * Chooses how a single table is read the way PostgreSQL's planner does (ADR 0017): sequential scan, index scan or bitmap heap scan, by the documented cost
 * model (`seq_page_cost`, `random_page_cost`, `cpu_*_cost`) and row estimates from the column statistics `ANALYZE` keeps. Row estimates use the
 * documented rules (most common values, histogram interpolation, default selectivities); they can differ from the server's by a row or two, so the
 * promise is the shape of the plan, measured against the server, not its numbers.
 */
/** The rows the server reads for its statistics (300 times the default statistics target): a bigger table is sampled, so its estimates are not reproducible. */
private const val SAMPLED_ROWS = 30000

private fun sampledTable() =
    "a table of more than $SAMPLED_ROWS rows (the server samples its statistics, so its estimates differ from run to run)"

internal class Planner(private val s: EngineSession) {
    /** How a table is read: [kind] is `seq`, `index`, `bitmap` or `bitmapor`; [index] the index used; [quals] the conditions the index answers. */
    class Path(val kind: String, val index: String? = null, val quals: List<Expr> = emptyList())
    class Node(val head: String, val startup: Double, val total: Double, val rows: Long, val width: Int, val details: List<String> = emptyList(), val children: List<Node> = emptyList(), val path: Path? = null, /** The sort order the rows come out in: (column, descending) pairs. */ val order: List<Pair<Int, Boolean>> = emptyList())

    /** The access path the planner chooses for reading [t] with [where] (what a serializable transaction's predicate locks follow). */
    fun pathFor(t: Table, where: Expr?, wanted: List<Expr> = emptyList()): Path {
        val q = S.Select(items = listOf(com.sunbeamforce.lethe.sql.SelectItem.Star(null)), from = listOf(com.sunbeamforce.lethe.sql.TableRef(com.sunbeamforce.lethe.sql.QName(t.schema, t.name), null)), where = where, orderBy = emptyList(), limit = null, offset = null)
        return planSelect(q).let { n -> n.path ?: n.children.firstOrNull()?.path } ?: Path("seq")
    }

    private fun setting(name: String, d: Double) = s.settings[name]?.toDoubleOrNull() ?: d
    private val seqPage get() = setting("seq_page_cost", 1.0)
    private val randomPage get() = setting("random_page_cost", 4.0)
    private val cpuTuple get() = setting("cpu_tuple_cost", 0.01)
    private val cpuIndexTuple get() = setting("cpu_index_tuple_cost", 0.005)
    private val cpuOperator get() = setting("cpu_operator_cost", 0.0025)
    private fun on(name: String) = (s.settings[name] ?: "on").lowercase() in setOf("on", "true", "1", "yes")
    private val disabled = 1.0e10

    /** [actual]: for EXPLAIN ANALYZE, the rows the statement produced (or changed) and the milliseconds it took. */
    fun explain(st: S.Explain, a: Analyzer, actual: Pair<Long, Double>? = null): List<String> {
        val costs = st.options["costs"] != "false" && st.options["costs"] != "off"
        val strict = !ExplainGuard.approximate()
        if (strict) ExplainGuard.checkOptions(st.options) else s.notices += PgNotice("NOTICE", "00000", "EXPLAIN output is approximate (lethe.explain=approximate)")
        val folded = ExplainGuard.foldStatement(st.query)
        antiJoinPlan(folded)?.let { anti ->
            val lines = render(anti, costs)
            return if (actual == null) lines else withActual(lines, anti, costs, st.options, actual)
        }
        explaining = true
        ExplainGuard.seventeen = s.engine.version.isAtLeast17
        if (strict) ExplainGuard.check(folded, notNull = { col -> (folded as? S.Select)?.from?.singleOrNull()?.let { it as? com.sunbeamforce.lethe.sql.TableRef }?.let { r -> runCatching { s.tableOf(r.name).columns.firstOrNull { c -> c.name == col }?.notNull }.getOrNull() } ?: false }, colType = { q, n ->
            val refs = ArrayList<com.sunbeamforce.lethe.sql.TableRef>(); (folded as? S.Select)?.from?.forEach { f -> AstWalk.visit(f) { x, _ -> if (x is com.sunbeamforce.lethe.sql.TableRef) refs += x } }
            (folded as? S.Update)?.let { refs += it.table }; (folded as? S.Delete)?.let { refs += it.table }
            refs.firstNotNullOfOrNull { r -> val tb = runCatching { s.tableOf(r.name) }.getOrNull(); if (tb != null && (q == null || q == (r.alias ?: tb.name)) ) tb.columns.firstOrNull { c -> c.name == n }?.type else null }
        }, relation = { r ->
            if (r.sample != null) "TABLESAMPLE" else when (val rel = runCatching { s.relationOf(r.name) }.getOrNull()) {
                is Table -> if (rel.foreignServer != null) s.foreignTables.noHandler(rel) else if (rel.partitions.isNotEmpty() || rel.partitionParent != null) "a partitioned table" else if (rel.inheritChildren.isNotEmpty() && !r.only) "a table with inheritance children" else if (rel.inheritParents.isNotEmpty()) "a table that inherits" else if (rel.rowSecurity) "a table with row level security"
                    else if (s.engine.version.major >= 18 && rel.relTuples < 0f && rangeOnIndexedColumn(rel, conjuncts((folded as? S.Select)?.where))) "a range condition on an indexed column of a table that was never analyzed (PostgreSQL 18 sizes it from its pages)"
                    else if (rel.stats.isNotEmpty() && rel.relTuples > SAMPLED_ROWS) sampledTable()
                    else null
                null -> null
                else -> "a view or other non-table relation"
            } })
        val plan = when (val q = folded) {
            is S.Select -> if (q.from.isEmpty() && q.setOp == null) constantPlan(q, a) else if (q.from.size > 1 || q.from.singleOrNull() is com.sunbeamforce.lethe.sql.Join) planJoin(q) ?: throw PgException("0A000", "EXPLAIN of this join is not supported yet") else planSelect(q)
            is S.Update -> dml("Update", q.table, q.where, setWidth(q), q.set.sumOf { countOps(it.value) })
            is S.Delete -> dml("Delete", q.table, q.where, 6)
            is S.Insert -> insertPlan(q)
            else -> throw PgException("0A000", "EXPLAIN is not supported for this statement yet")
        }
        explaining = false
        if (s.engine.version.major >= 19) refuseUnmodelled19(plan)
        val lines = render(plan, costs)
        if (actual == null) return lines
        return withActual(lines, plan, costs, st.options, actual)
    }

    /**
     * `NOT EXISTS` over two plain tables as a Hash Anti Join, only where it is exact (plan M7c, stage H3a-narrow); null for any other query.
     * `-Dlethe.explain.anti=false` switches it off.
     */
    private fun antiJoinPlan(q: S): Node? {
        if (System.getProperty("lethe.explain.anti") == "false" || ExplainGuard.approximate() || q !is S.Select) return null
        val costs = AntiJoin.Costs(
            seqPage, cpuTuple, cpuOperator, on("enable_hashjoin"),
            !(on("enable_nestloop") && on("enable_mergejoin") && on("enable_seqscan") && on("enable_indexscan") && on("enable_material")),
        )
        return AntiJoin(s, costs) { t -> relOf(t).let { it.pages to it.tuples } }.plan(q)
    }

    /** True for an expression made of constants alone (literals, casts of them, arithmetic on them): the planner folds it, so it adds no cost of its own. */
    private fun constantOnly(e: Expr): Boolean = when (e) {
        is Expr.Const -> true
        is Expr.Cast -> constantOnly(e.arg)
        is Expr.Unary -> constantOnly(e.arg)
        is Expr.Binary -> e.op in setOf("+", "-", "*", "/", "%") && constantOnly(e.left) && constantOnly(e.right)
        else -> false
    }

    /**
     * A SELECT without FROM is a `Result` node, a bare VALUES list a `Values Scan` (`Result` when it has one row): one tuple's cost, and the Values Scan a tuple's and an operator's cost
     * for each row. The width is the sum of the column widths (a type without a fixed length counts 32). Anything that is not constants alone is refused.
     */
    private fun constantPlan(q: S.Select, a: Analyzer): Node {
        fun refuse(what: String): Nothing = throw PgException("0A000", "EXPLAIN of $what is not supported yet")
        if (q.where != null || q.groupBy.isNotEmpty() || q.having != null || q.orderBy.isNotEmpty() || q.limit != null || q.offset != null || q.distinct || q.distinctOn.isNotEmpty() ||
            q.locking.isNotEmpty() || q.with.isNotEmpty()) refuse("a SELECT without FROM and with clauses")
        fun width(e: Expr) = a.bind(e, Scope.EMPTY).type.let { t -> if (t.typlen > 0) t.typlen else 32 }
        val values = q.values
        if (values != null) {
            if (values.isEmpty() || values.any { r -> r.size != values[0].size || r.any { !constantOnly(it) } }) refuse("VALUES of anything but constants")
            val w = values[0].indices.sumOf { c ->
                if (values.map { r -> a.bind(r[c], Scope.EMPTY).type.oid }.toSet().size > 1) refuse("VALUES whose rows have different types in a column")
                width(values[0][c])
            }
            return if (values.size == 1) Node("Result", 0.0, cpuTuple, 1, w) else Node("Values Scan on \"*VALUES*\"", 0.0, values.size * (cpuOperator + cpuTuple), values.size.toLong(), w)
        }
        val items = q.items.map { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr ?: refuse("a SELECT without FROM and with * in it") }
        if (items.any { !constantOnly(it) }) refuse("a SELECT without FROM that calls functions or reads columns")
        return Node("Result", 0.0, cpuTuple, 1, items.sumOf { width(it) })
    }

    /** PostgreSQL 19 costs sorts under LIMIT and merge joins differently from 16 to 18 (it often reads an index in order instead); those shapes are refused by name until the 19 cost model is measured. */
    private fun refuseUnmodelled19(n: Node) {
        if (n.head == "Limit" && n.children.firstOrNull()?.head == "Sort") throw PgException("0A000", "EXPLAIN of a sorted LIMIT is not supported yet under PostgreSQL 19")
        if (n.head.endsWith("Merge Join") || n.head == "Merge Join") throw PgException("0A000", "EXPLAIN of a merge join is not supported yet under PostgreSQL 19")
        n.children.forEach(::refuseUnmodelled19)
    }

    /** EXPLAIN ANALYZE: the node that produced the rows gets `(actual ... rows=N loops=1)` (the statement ran once, so only its own row count is known), then the timings. */
    private fun withActual(lines: List<String>, plan: Node, costs: Boolean, options: Map<String, String>, actual: Pair<Long, Double>): List<String> {
        val timing = options["timing"] != "false" && options["timing"] != "off"
        val summary = options["summary"] != "false" && options["summary"] != "off"
        fun ms(x: Double) = String.format(java.util.Locale.ROOT, "%.3f", x)
        val isDml = plan.head.startsWith("Update on") || plan.head.startsWith("Delete on") || plan.head.startsWith("Insert on")
        val topRows = if (isDml) 0L else actual.first
        val shown = { rows: Long -> if (s.engine.version.major >= 18) "$rows.00" else "$rows" }          // PostgreSQL 18 prints the average row count with two decimals
        fun note(rows: Long) = if (timing) " (actual time=${ms(0.0)}..${ms(actual.second)} rows=${shown(rows)} loops=1)" else " (actual rows=${shown(rows)} loops=1)"
        val out = ArrayList(lines)
        out[0] = out[0] + note(topRows)
        if (isDml) { val child = out.indexOfFirst { it.trimStart().startsWith("->") }; if (child > 0) out[child] = out[child] + note(actual.first) }
        if (summary) { out += "Planning Time: ${ms(0.0)} ms"; out += "Execution Time: ${ms(actual.second)} ms" }
        return out
    }

    /** `Update on t` and `Delete on t` over the scan that finds the rows: the node adds no cost of its own; the scan carries the row id (6 bytes) and the new column values. */
    private fun dml(verb: String, ref: com.sunbeamforce.lethe.sql.TableRef, where: Expr?, width: Int, ops: Int = 0): Node {
        val t = s.tableOf(ref.name)
        val scan = planSelect(S.Select(items = listOf(com.sunbeamforce.lethe.sql.SelectItem.Star(null)), from = listOf(ref), where = where, orderBy = emptyList(), limit = null, offset = null), widthOverride = width, extraOps = ops)
        return Node("$verb on ${t.name}" + (if (ref.alias != null) " ${ref.alias}" else ""), scan.startup, scan.total, 0, 0, emptyList(), listOf(scan))
    }

    private fun setWidth(q: S.Update): Int { val t = s.tableOf(q.table.name); var w = 6; for (a in q.set) t.columns.firstOrNull { it.name == a.column }?.let { c -> w += if (c.type.typlen > 0) c.type.typlen else (t.stats[c.name]?.avgWidth ?: avgWidth(c.type)) }; return w }

    private fun insertPlan(q: S.Insert): Node {
        val t = s.tableOf(q.table)
        val child: Node = when {
            q.rows != null && q.rows!!.size == 1 -> Node("Result", 0.0, cpuTuple, 1, valuesWidth(t, q), emptyList())
            q.rows != null -> Node("Values Scan on \"*VALUES*\"", 0.0, q.rows!!.size * (cpuTuple + cpuOperator * 2.0 * 0.0 + 0.005), q.rows!!.size.toLong(), valuesWidth(t, q), emptyList())
            q.query != null -> planSelect(q.query!!, aliasSelf = q.table)
            else -> throw PgException("0A000", "EXPLAIN of this INSERT is not supported yet")
        }
        return Node("Insert on ${t.name}", child.startup, child.total, 0, 0, emptyList(), listOf(child))
    }

    /** The width a select-list expression gets: a column its statistics width, a number literal 4, a string literal 32, arithmetic the width of its operand. */
    private fun exprWidth(t: Table, e: Expr): Int = when (e) {
        is Expr.ColumnRef -> colIndex(t, e)?.let { ci -> t.stats[t.columns[ci].name]?.avgWidth ?: avgWidth(t.columns[ci].type) } ?: 32
        is Expr.Const -> when (e.kind) { Expr.Const.Kind.INTEGER -> 4; Expr.Const.Kind.NUMERIC -> 32; Expr.Const.Kind.BOOLEAN -> 1; else -> 32 }
        is Expr.Binary -> if (e.op in setOf("+", "-", "*", "/", "%")) maxOf(exprWidth(t, e.left), exprWidth(t, e.right)).coerceAtMost(8) else 1
        is Expr.Cast -> exprWidth(t, e.arg)
        else -> 8
    }

    private fun valuesWidth(t: Table, q: S.Insert): Int { val cols = q.columns?.mapNotNull { n -> t.columns.firstOrNull { it.name == n } } ?: t.columns; return q.rows!![0].withIndex().sumOf { (i, e) -> val c = cols.getOrNull(i); if (e is Expr.Const && e.kind == Expr.Const.Kind.STRING && c != null) (if (c.type.typlen > 0) c.type.typlen else 32) else exprWidth(t, e) } }

    private fun rowWidth(t: Table) = t.columns.sumOf { c -> t.stats[c.name]?.avgWidth ?: avgWidth(c.type) }

    // ---- statistics of one table ------------------------------------------------------------------------------------------------------

    private class Rel(val t: Table, val pages: Double, val tuples: Double)

    private fun relOf(t: Table): Rel {
        val curPages = (if (t.data.sizer != null) t.data.layout.pageCount else t.relPages).toDouble()
        if (t.relTuples >= 0 && t.relPages > 0) return Rel(t, curPages, t.relTuples.toDouble() / t.relPages * curPages)
        if (t.relTuples >= 0) return Rel(t, curPages, t.relTuples.toDouble())
        // never analysed: the table is assumed to be at least 10 pages, filled at the density its row width gives
        val pages = maxOf(curPages, 10.0)
        var width = 0
        for (c in t.columns) width += avgWidth(c.type)
        val tupleWidth = HeapLayout.maxAlign(24 + width) + 4
        return Rel(t, pages, Math.floor((HeapLayout.PAGE - HeapLayout.PAGE_HEADER).toDouble() / tupleWidth * pages))
    }

    private fun avgWidth(t: PgType): Int = if (t.typlen > 0) t.typlen else when (t) { is VarcharType -> t.limit?.let { 4 + minOf(it, 32 - 4) } ?: 32; is CharType -> (t.limit ?: 1) + 4; is NumericType -> 32; else -> 32 }

    private fun clampRows(r: Double): Double = if (r <= 1.0) 1.0 else Math.rint(r)

    // ---- selectivity -----------------------------------------------------------------------------------------------------------------

    private fun colIndex(t: Table, e: Expr): Int? = (e as? Expr.ColumnRef)?.let { c -> t.columns.indexOfFirst { it.name == c.name }.takeIf { it >= 0 } }

    private fun constValue(t: Table, ci: Int, e: Expr): Any? = try {
        when (e) {
            is Expr.Const -> if (e.text == "@@P@@") ParamMarker else if (e.kind == Expr.Const.Kind.NULL) null else t.columns[ci].type.parse(e.text ?: "")
            is Expr.Cast -> constValue(t, ci, e.arg)
            else -> null
        }
    } catch (ex: Exception) { null }

    private fun toDouble(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is PgNumeric.Finite -> v.value.toDouble()
        is PgDate -> v.days.toDouble(); is PgTimestamp -> v.micros.toDouble()
        else -> null
    }

    private fun nDistinct(st: ColumnStats?, rows: Double): Double = when {
        st == null -> 200.0
        st.nDistinct < 0 -> -st.nDistinct * rows
        else -> st.nDistinct.toDouble()
    }

    private object ParamMarker

    private fun eqSel(t: Table, ci: Int, value: Any?, rel: Rel): Double {
        val st = t.stats[t.columns[ci].name]
        if (value === ParamMarker) return if (t.constraints.any { it.columns == listOf(ci) && it.keyExprs == null && it.where == null }) 1.0 / rel.tuples.coerceAtLeast(1.0) else 1.0 / nDistinct(st, rel.tuples).coerceAtLeast(1.0)          // the value comes from the outer row: one value of the column
        if (value == null) return 0.0
        if (st == null) return if (t.constraints.any { it.columns == listOf(ci) && it.keyExprs == null && it.where == null }) 1.0 / rel.tuples.coerceAtLeast(1.0) else 1.0 / 200
        val i = st.mcvValues.indexOfFirst { it != null && TypeSupport.compare(it, value) == 0 }
        if (i >= 0) return st.mcvFreqs[i].toDouble()
        val sumcommon = st.mcvFreqs.sumOf { it.toDouble() }
        val other = nDistinct(st, rel.tuples) - st.mcvValues.size
        return if (other <= 0) 0.0 else ((1.0 - sumcommon - st.nullFrac) / other).coerceIn(0.0, 1.0)
    }

    /** Fraction of the rows with column < (or <=) [value], MCVs plus histogram with linear interpolation inside a bin. */
    private fun ltSel(t: Table, ci: Int, value: Any?, orEqual: Boolean, rel: Rel): Double {
        val st = t.stats[t.columns[ci].name] ?: return 1.0 / 3
        if (value == null) return 0.0
        var mcvSel = 0.0
        for ((i, v) in st.mcvValues.withIndex()) if (v != null) { val c = TypeSupport.compare(v, value); if (c < 0 || (orEqual && c == 0)) mcvSel += st.mcvFreqs[i] }
        val sumcommon = st.mcvFreqs.sumOf { it.toDouble() }
        var hist = -1.0
        val h = st.histogram
        if (h.size >= 2) {
            val lo = h.count { val c = TypeSupport.compare(it!!, value); c < 0 || (orEqual && c == 0) }
            hist = when {
                lo <= 0 -> 0.0
                lo >= h.size -> 1.0
                else -> {
                    val a = toDouble(h[lo - 1]); val b = toDouble(h[lo]); val x = toDouble(value)
                    val binfrac = if (a != null && b != null && x != null && b > a) ((x - a) / (b - a)).coerceIn(0.0, 1.0) else 0.5
                    ((lo - 1) + binfrac) / (h.size - 1)
                }
            }
        }
        val rest = 1.0 - st.nullFrac - sumcommon
        val sel = mcvSel + (if (hist >= 0) hist else 0.5) * rest
        return sel.coerceIn(0.0, 1.0)
    }

    /** Selectivity of one qualification; unknown shapes get the planner's defaults. */
    private fun selectivity(t: Table, e: Expr, rel: Rel): Double = when (e) {
        is Expr.And -> andSel(t, e.args, rel)
        is Expr.Or -> e.args.fold(0.0) { acc, x -> val p = selectivity(t, x, rel); acc + p - acc * p }
        is Expr.Not -> 1.0 - selectivity(t, e.arg, rel)
        is Expr.ColumnRef -> colIndex(t, e)?.takeIf { t.columns[it].type === Bool }?.let { eqSel(t, it, true, rel) } ?: (1.0 / 3)          // a boolean column on its own is true for the share of rows the statistics give
        is Expr.Like -> { val ci = colIndex(t, e.arg); val pre = likePrefix(e); if (e.negated || e.caseInsensitive || ci == null || pre == null) 0.005 else { val lo = ltSel(t, ci, pre, false, rel); val hi = ltSel(t, ci, pre.dropLast(1) + (pre.last() + 1), false, rel); ((hi - lo).coerceAtLeast(0.0) * 0.5).coerceAtLeast(0.0001) } }
        is Expr.IsNull -> { val ci = colIndex(t, e.arg); val nf = ci?.let { t.stats[t.columns[it].name]?.nullFrac?.toDouble() } ?: 0.005; if (e.negated) 1.0 - nf else nf }
        is Expr.In -> { val ci = colIndex(t, e.arg); if (ci == null) 0.5 else { val p = e.values.sumOf { eqSel(t, ci, constValue(t, ci, it), rel) }.coerceAtMost(1.0); if (e.negated) 1.0 - p else p } }
        is Expr.Binary -> {
            val l = colIndex(t, e.left); val r = colIndex(t, e.right)
            val (ci, op, other) = when { l != null && r == null -> Triple(l, e.op, e.right); r != null && l == null -> Triple(r, flip(e.op), e.left); else -> Triple(null, e.op, e.right) }
            if (ci == null) (if (e.op == "=") 0.005 else 1.0 / 3)
            else { val v = constValue(t, ci, other); val nf = t.stats[t.columns[ci].name]?.nullFrac?.toDouble() ?: 0.0
                when (op) {
                    "=" -> eqSel(t, ci, v, rel)
                    "<>", "!=" -> (1.0 - eqSel(t, ci, v, rel) - nf).coerceIn(0.0, 1.0)
                    "<" -> ltSel(t, ci, v, false, rel); "<=" -> ltSel(t, ci, v, true, rel)
                    ">" -> (1.0 - nf - ltSel(t, ci, v, true, rel)).coerceIn(0.0, 1.0); ">=" -> (1.0 - nf - ltSel(t, ci, v, false, rel)).coerceIn(0.0, 1.0)
                    else -> 1.0 / 3 } }
        }
        else -> 1.0 / 3
    }

    /** Product of the selectivities; two inequalities on one column (a range) are estimated together: upper + lower - 1, or 0.005 without statistics. */
    private fun andSel(t: Table, args: List<Expr>, rel: Rel): Double {
        val used = HashSet<Int>(); var sel = 1.0
        val ranges = HashMap<Int, Pair<Int, Int>>()          // column -> (index of its lower bound, index of its upper bound) among args
        for ((i, x) in args.withIndex()) if (x is Expr.Binary && x.op in setOf("<", "<=", ">", ">=")) {
            val l = colIndex(t, x.left); val r = colIndex(t, x.right)
            val (ci, op) = if (l != null && r == null) l to x.op else if (r != null && l == null) r to flip(x.op) else continue
            val cur = ranges[ci]
            if (op.startsWith(">")) { if (cur == null || cur.first < 0) ranges[ci] = (i to (cur?.second ?: -1)) } else if (cur == null || cur.second < 0) ranges[ci] = ((cur?.first ?: -1) to i)
        }
        for ((ci, pair) in ranges) if (pair.first >= 0 && pair.second >= 0) {
            val lo = selectivity(t, args[pair.first], rel); val hi = selectivity(t, args[pair.second], rel)
            sel *= if (t.stats[t.columns[ci].name] == null) 0.005 else (hi + lo - 1.0 + (t.stats[t.columns[ci].name]?.nullFrac ?: 0f)).coerceAtLeast(0.0001)
            used += pair.first; used += pair.second
        }
        for ((i, x) in args.withIndex()) if (i !in used) sel *= selectivity(t, x, rel)
        return sel
    }

    private fun flip(op: String) = when (op) { "<" -> ">"; "<=" -> ">="; ">" -> "<"; ">=" -> "<="; else -> op }

    /** True when one of [conds] compares a leading index column with `<`, `<=`, `>` or `>=`. */
    private fun rangeOnIndexedColumn(t: Table, conds: List<Expr>): Boolean {
        val leading = t.constraints.filter { !it.isIndex && it.keyExprs == null }.mapNotNull { it.columns.firstOrNull() }.toSet() + t.plainIndexes.values.mapNotNull { it.firstOrNull() }
        return conds.any { c -> c is Expr.Binary && c.op in setOf("<", "<=", ">", ">=") && listOf(c.left, c.right).any { x -> x is Expr.ColumnRef && t.columnIndex(x.name).let { it >= 0 && it in leading } } }
    }

    private fun conjuncts(e: Expr?): List<Expr> = when (e) { null -> emptyList(); is Expr.And -> e.args.flatMap { conjuncts(it) }; else -> listOf(e) }

    // ---- paths -----------------------------------------------------------------------------------------------------------------------

    private class Idx(val name: String, val cols: List<Int>, val unique: Boolean)

    private fun indexesOf(t: Table): List<Idx> =
        t.constraints.filter { it.keyExprs == null && it.where == null && it.columns.isNotEmpty() }.map { Idx(it.name, it.columns, true) } + t.plainIndexes.map { (n, c) -> Idx(n, c, false) }

    /** An estimate of a btree's size: entries per leaf page from the key width (90% full as an index built in key order is), and the height above the leaves. */
    private class IdxStats(val pages: Double, val tuples: Double, val height: Int)

    /** Pages an index of [t] occupies now (meta page, leaves and the levels above), by the size model the costs use. */
    internal fun indexPages(t: Table, name: String): Int {
        val ix = indexesOf(t).firstOrNull { it.name == name } ?: return (if (t.data.scan().none { it.visibleTo(s.snapshot()) }) 1 else 2)
        // the real size follows the rows that are there now, not the statistics of the last ANALYZE
        val snap = s.snapshot(); val live = t.data.scan().count { it.visibleTo(snap) }.toDouble()
        val pages = (if (t.data.sizer != null) t.data.layout.pageCount else t.relPages).toDouble()
        if (live == 0.0) return 1          // an index with no rows is its meta page only
        return idxStats(t, ix, Rel(t, pages, live)).pages.toInt().coerceAtLeast(1)
    }

    private fun idxStats(t: Table, ix: Idx, rel: Rel): IdxStats {
        var key = 0; for (c in ix.cols) key += t.columns[c].type.let { if (it.typlen > 0) it.typlen else 12 }
        val entry = HeapLayout.maxAlign(8 + key) + 4
        val perLeaf = Math.floor((HeapLayout.PAGE - HeapLayout.PAGE_HEADER - 16) * 0.9 / entry).coerceAtLeast(1.0)
        // a repeated key is stored once with a list of row pointers (6 bytes each): its entry grows with the number of copies
        val usable = (HeapLayout.PAGE - HeapLayout.PAGE_HEADER - 16) * 0.9
        var bytes = rel.tuples * entry
        // repeated keys share an entry (deduplication) except for types whose equal values can look different: numeric and floating point
        val dedup = ix.cols.none { t.columns[it].type.let { ty -> ty is NumericType || ty === Float4 || ty === Float8 } }
        if (!ix.unique && dedup) { var b = 0.0; for (c in keyCounts(t, ix).values) b += if (c == 1) entry.toDouble() else (HeapLayout.maxAlign(8 + key + 6 * c) + 4).toDouble(); if (b > 0.0) bytes = b }
        val full = HeapLayout.PAGE - HeapLayout.PAGE_HEADER - 16.0
        val leaves = (if (ix.name !in t.bulkBuilt && bytes <= full) 1.0 else Math.ceil(bytes / usable)).coerceAtLeast(1.0)          // grown by inserts, one leaf holds everything until it is full
        var height = 0; var level = leaves; val fan = perLeaf.coerceAtLeast(2.0)
        while (level > 1) { level = Math.ceil(level / fan); height++ }
        return IdxStats(leaves + height + 1.0, rel.tuples, height)
    }

    /** How many different keys the index holds (counted from the rows: the real index is sized by them, since repeated keys share an entry). */
    private fun keyCounts(t: Table, ix: Idx): Map<List<Any?>, Int> {
        val snap = s.snapshot(); val m = HashMap<List<Any?>, Int>()
        for (v in t.data.scan()) if (v.visibleTo(snap)) m.merge(ix.cols.map { v.values[it] }, 1, Int::plus)
        return m
    }

    private fun actualDistinct(t: Table, ix: Idx): Double {
        val snap = s.snapshot(); val seen = HashSet<List<Any?>>()
        for (v in t.data.scan()) if (v.visibleTo(snap)) seen += ix.cols.map { v.values[it] }
        return seen.size.toDouble()
    }

    private fun mackertLohman(tuples: Double, pages: Double): Double {
        val t = pages.coerceAtLeast(1.0); val b = 524288.0
        var p = if (t <= b) minOf((2 * t * tuples) / (2 * t + tuples), t) else t
        return Math.ceil(p)
    }

    /** How many times the scan being planned is repeated (the outer rows of a nested loop probing it); 1 for an ordinary scan. */
    private var loopCount = 1.0

    private fun planSelect(q: S.Select, widthOverride: Int? = null, aliasSelf: com.sunbeamforce.lethe.sql.QName? = null, extraOps: Int = 0): Node {
        if (q.from.size != 1 || q.from[0] !is com.sunbeamforce.lethe.sql.TableRef) throw PgException("0A000", "EXPLAIN is only supported for a single table yet")
        val ref = q.from[0] as com.sunbeamforce.lethe.sql.TableRef
        val t = s.tableOf(ref.name)
        val tn = if (aliasSelf != null && aliasSelf.name == t.name) "${t.name} ${t.name}_1" else (ref.alias?.let { "${t.name} $it" } ?: t.name)          // a second reference to the table INSERT writes gets the alias _1
        val rel = relOf(t)
        val quals = ExplainGuard.orderQuals(conjuncts(q.where))
        val sel = andSel(t, quals, rel)
        val rows = clampRows(rel.tuples * sel)
        val countOnly = q.items.size == 1 && (q.items[0] as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr.let { it is Expr.Call && it.name.name == "count" && it.star }
        fun colWidth(c: Column) = t.stats[c.name]?.avgWidth ?: avgWidth(c.type)
        val wanted: List<Column> = if (countOnly) emptyList() else if (q.items.any { it is com.sunbeamforce.lethe.sql.SelectItem.Star }) t.columns else q.items.mapNotNull { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr?.let { x -> colIndex(t, x) }?.let { ci -> t.columns[ci] } }
        val itemWidth = if (q.items.any { it is com.sunbeamforce.lethe.sql.SelectItem.Star } || countOnly) null else q.items.sumOf { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr?.let { x -> if (isAgg(x)) 0 else exprWidth(t, x) } ?: 0 }
        val width = widthOverride ?: itemWidth ?: wanted.sumOf { colWidth(it) }
        val qualCost = cpuOperator * quals.count { it !is Expr.ColumnRef }          // a boolean column on its own is tested without an operator
        // operators in the select list (or the new values of an UPDATE) are evaluated for every row the scan returns
        val tlOps = extraOps + q.items.sumOf { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr?.let { x -> if (isAgg(x)) 0 else countOps(x) } ?: 0 }
        val seqTotal = rel.pages * seqPage + rel.tuples * (cpuTuple + qualCost) + rows * cpuOperator * tlOps + (if (on("enable_seqscan")) 0.0 else disabled)
        var best = Node("Seq Scan on $tn", 0.0, seqTotal, rows.toLong(), width, if (quals.isEmpty()) emptyList() else listOf("Filter: ${text(t, joined(ExplainGuard.filterOrder(quals)))}"), path = Path("seq"))
        val cands = ArrayList<Node>().also { it += best }
        fun offer(total: Double, startup: Double, n: Node) { cands += n; if (cheaper(total, startup, best)) best = n }
        // ORDER BY a plain column list: the order an index scan can provide
        // min(col) or max(col) alone: the first row of an index in order may answer it
        val minmax: Pair<Int, Boolean>? = q.items.singleOrNull()?.let { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr as? Expr.Call }?.takeIf { it.name.name in setOf("min", "max") && it.args.size == 1 && !it.distinct && it.over == null && q.groupBy.isEmpty() && q.where == null }
            ?.let { c -> colIndex(t, c.args[0])?.let { it to (c.name.name == "max") } }
        val wantOrder: List<Pair<Int, Boolean>>? = if (minmax != null) listOf(minmax) else q.orderBy.map { ob -> colIndex(t, ob.expr)?.let { it to ob.descending } ?: return@map null }.let { l -> if (l.isEmpty() || l.any { it == null }) null else l.map { it!! } }
        // an index in GROUP BY order also lets the aggregate work on sorted input
        val candOrder: List<Pair<Int, Boolean>>? = wantOrder ?: q.groupBy.takeIf { it.isNotEmpty() }?.map { colIndex(t, it)?.let { c -> c to false } }?.let { l -> if (l.any { it == null }) null else l.map { it!! } }
        // bitmap index scans that could be combined with BitmapAnd
        class BmCand(val ix: Idx, val used: List<Expr>, val idxTotal: Double, val allSel: Double, val numIdxTuples: Double)
        val bmCands = ArrayList<BmCand>()
        // index paths
        for (ix in indexesOf(t)) {
            val used = ArrayList<Expr>(); var idxSel = 1.0
            // every condition on an index column is an index condition; only those up to the first column without an equality bound the part of the index that is read
            var boundary = true; var bounded = false; var allSel = 1.0
            for (c in ix.cols) {
                val onCol = quals.filter { x -> usesColumn(t, x, c) }
                if (onCol.isEmpty()) { boundary = false; continue }
                used += onCol; allSel *= andSel(t, onCol, rel)
                if (boundary) { idxSel *= andSel(t, onCol, rel); bounded = true; if (onCol.none { isEq(it) }) boundary = false }
            }
            // columns an equality condition pins down add nothing to the order, so an index (g, h) with g = 3 gives h order
            val pinned = ix.cols.takeWhile { c -> quals.any { x -> x is Expr.Binary && x.op == "=" && usesColumn(t, x, c) } }
            val effCols = ix.cols.drop(pinned.size)
            val ordered = candOrder != null && candOrder.size <= effCols.size && candOrder.indices.all { effCols[it] == candOrder[it].first } && candOrder.map { it.second }.distinct().size == 1
            val partial = candOrder != null && !ordered && effCols.isNotEmpty() && candOrder.first().first == effCols.first()          // the index gives the first sort key(s): an incremental sort can finish the job
            if (used.isEmpty() && !ordered && !partial) continue
            val rest = quals.filter { it !in used || it is Expr.Like }          // a LIKE is still checked as a filter on what the index range returns
            val ist = idxStats(t, ix, rel)
            val numIdxTuples = clampRows(rel.tuples * idxSel)
            val idxPages = Math.ceil(numIdxTuples * ist.pages / ist.tuples).coerceAtLeast(1.0)
            val idxQualCost = cpuOperator * used.size
            val descent = Math.ceil(Math.log(maxOf(ist.tuples, 1.0)) / Math.log(2.0)) * cpuOperator + (ist.height + 1) * 50.0 * cpuOperator
            val scans = used.filterIsInstance<Expr.In>().firstOrNull()?.values?.size?.toDouble() ?: 1.0          // an IN list is one index descent per value
            // an index probed once per outer row of a join: the pages it touches are cached between probes, so each probe pays for its share of the distinct pages
            val perScanIdxPages = Math.ceil(numIdxTuples / scans * ist.pages / ist.tuples).coerceAtLeast(1.0).let { pg -> if (loopCount > 1.0) mackertLohman(pg * loopCount, ist.pages) / loopCount else pg }
            val idxTotal = scans * (perScanIdxPages * randomPage + (cpuIndexTuple + idxQualCost) * numIdxTuples / scans + descent)
            val tuplesFetched = clampRows(rel.tuples * allSel)          // the heap is visited for every row all the index conditions pass, the index itself is read for the bounded part only
            // heap: the more the index order follows the heap order, the nearer the cost is to reading consecutive pages
            val corr = ix.cols.firstOrNull()?.let { t.stats[t.columns[it].name]?.correlation?.toDouble() } ?: 0.0
            val pagesML = if (loopCount > 1.0) mackertLohman(tuplesFetched * loopCount, rel.pages) / loopCount else mackertLohman(tuplesFetched, rel.pages)
            val maxIO = pagesML * randomPage
            val pagesCorr = Math.ceil(idxSel * rel.pages).coerceAtLeast(1.0)
            val minIO = if (loopCount > 1.0) maxIO else randomPage + (pagesCorr - 1) * seqPage
            val run = maxIO + corr * corr * (minIO - maxIO)
            val cpu = tuplesFetched * (cpuTuple + cpuOperator * rest.size)
            val scanTotal = idxTotal + run + cpu + sel * rel.tuples.coerceAtLeast(1.0).let { clampRows(it) } * cpuOperator * tlOps + (if (on("enable_indexscan")) 0.0 else disabled)
            val scanRows = clampRows(rel.tuples * sel)
            val needed = HashSet<Int>().also { n -> wanted.forEach { c -> n += t.columns.indexOf(c) }; quals.forEach { x -> t.columns.indices.forEach { ci -> if (mentions(x, t.columns[ci].name)) n += ci } }
                // columns read inside select-list expressions, aggregate arguments, GROUP BY, HAVING and ORDER BY count too
                (q.items.mapNotNull { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr } + q.groupBy + listOfNotNull(q.having) + q.orderBy.map { it.expr }).forEach { x -> AstWalk.visit(x) { nd, _ -> if (nd is Expr.ColumnRef) colIndex(t, nd)?.let { ci -> n += ci } } } }
            val onlyIndex = needed.all { it in ix.cols }
            val idxDetails = (if (used.isEmpty()) emptyList() else listOf("Index Cond: ${idxText(t, used)}")) + (if (rest.isEmpty()) emptyList() else listOf("Filter: ${text(t, joined(ExplainGuard.filterOrder(rest)))}"))
            val backward = (ordered || partial) && candOrder!![0].second
            offer(scanTotal, descent, Node("Index ${if (onlyIndex) "Only " else ""}Scan ${if (backward) "Backward " else ""}using ${ix.name} on $tn", descent, scanTotal, scanRows.toLong(), width, idxDetails, path = Path("index", ix.name, used),
                order = effCols.map { it to (if (ordered || partial) candOrder!![0].second else false) }.let { o -> if (partial) o.take(candOrder!!.indices.takeWhile { i -> i < effCols.size && effCols[i] == candOrder[i].first }.size) else o }))
            if (used.isEmpty()) continue
            // bitmap heap scan
            if (bounded) bmCands += BmCand(ix, used.toList(), idxTotal, allSel, numIdxTuples)
            val bmIdxTotal = idxTotal; val bmStartup = idxTotal + 0.1 * cpuOperator * numIdxTuples
            val bmPages = pagesML
            val perPage = if (bmPages >= 2.0) randomPage - (randomPage - seqPage) * Math.sqrt(bmPages / rel.pages.coerceAtLeast(1.0)) else randomPage
            val bmRun = bmPages * perPage + tuplesFetched * (cpuTuple + cpuOperator * (used.size + rest.size))
            val bmTotal = bmStartup + bmRun + clampRows(rel.tuples * sel) * cpuOperator * tlOps + (if (on("enable_bitmapscan")) 0.0 else disabled)
            offer(bmTotal, bmStartup, Node("Bitmap Heap Scan on $tn", bmStartup, bmTotal, scanRows.toLong(), width,
                (if (used.any { it is Expr.Like }) emptyList() else listOf("Recheck Cond: ${idxText(t, used)}")) + (if (rest.isEmpty()) emptyList() else listOf("Filter: ${text(t, joined(ExplainGuard.filterOrder(rest)))}")),
                listOf(Node("Bitmap Index Scan on ${ix.name}", 0.0, bmIdxTotal, numIdxTuples.toLong(), 0, listOf("Index Cond: ${idxText(t, used)}"))), Path("bitmap", ix.name, used)))
        }
        // several indexes, each on different conditions: their bitmaps are ANDed when that costs less than the best single bitmap (greedy, cheapest index first)
        if (bmCands.size >= 2 && on("enable_bitmapscan")) {
            fun heap(idxCost: Double, sel: Double, usedAll: List<Expr>): Pair<Double, Double> {
                val fetched = clampRows(rel.tuples * sel); val pages = mackertLohman(fetched, rel.pages)
                val perPage = if (pages >= 2.0) randomPage - (randomPage - seqPage) * Math.sqrt(pages / rel.pages.coerceAtLeast(1.0)) else randomPage
                val restN = quals.count { it !in usedAll }
                val startup = idxCost + 0.1 * cpuOperator * fetched
                return startup to startup + pages * perPage + fetched * (cpuTuple + cpuOperator * (usedAll.size + restN))
            }
            val sorted = bmCands.sortedBy { it.idxTotal }
            val chosen = arrayListOf(sorted[0]); var usedAll: List<Expr> = sorted[0].used; var sel = sorted[0].allSel; var idxCost = sorted[0].idxTotal
            var cur = heap(idxCost + 0.1 * cpuOperator * sorted[0].numIdxTuples, sel, usedAll).second
            for (c in sorted.drop(1)) {
                if (c.used.any { it in usedAll }) continue
                val nIdx = idxCost + c.idxTotal; val nSel = sel * c.allSel; val nUsed = usedAll + c.used
                val andCost = nIdx + 0.1 * cpuOperator * (chosen.sumOf { it.numIdxTuples } + c.numIdxTuples) + 100.0 * cpuOperator
                val cand = heap(andCost, nSel, nUsed).second
                if (cand < cur) { chosen += c; usedAll = nUsed; sel = nSel; idxCost = nIdx; cur = cand }
            }
            if (chosen.size >= 2) {
                val andCost = idxCost + 0.1 * cpuOperator * chosen.sumOf { it.numIdxTuples } + 100.0 * cpuOperator
                val (startup, total) = heap(andCost, sel, usedAll)
                val rest = quals.filter { it !in usedAll }
                val kids = chosen.map { c -> Node("Bitmap Index Scan on ${c.ix.name}", 0.0, c.idxTotal, c.numIdxTuples.toLong(), 0, listOf("Index Cond: ${idxText(t, c.used)}")) }
                val sumTotal = kids.sumOf { it.total } + 100.0 * cpuOperator
                offer(total + clampRows(rel.tuples * sel) * cpuOperator * tlOps, startup, Node("Bitmap Heap Scan on $tn", startup, total + clampRows(rel.tuples * sel) * cpuOperator * tlOps, clampRows(rel.tuples * sel).toLong(), width,
                    listOf("Recheck Cond: ${text(t, joined(usedAll))}") + (if (rest.isEmpty()) emptyList() else listOf("Filter: ${text(t, joined(ExplainGuard.filterOrder(rest)))}")),
                    listOf(Node("BitmapAnd", sumTotal, sumTotal, clampRows(rel.tuples * sel).toLong(), 0, emptyList(), kids)), Path("bitmapand", null, usedAll)))
            }
        }
        // a top-level OR whose arms each use an index: one bitmap index scan per arm, combined
        (q.where as? Expr.Or)?.let { or ->
            val arms = ArrayList<Node>(); var armRows = 0.0
            for (arm in or.args) {
                var bestArm: Node? = null
                for (ix in indexesOf(t)) {
                    if (!usesColumn(t, arm, ix.cols[0]) && !(arm is Expr.And && arm.args.any { usesColumn(t, it, ix.cols[0]) })) continue
                    val aSel = selectivity(t, arm, rel); val tuples = clampRows(rel.tuples * aSel); val ist = idxStats(t, ix, rel)
                    val descent = Math.ceil(Math.log(maxOf(ist.tuples, 1.0)) / Math.log(2.0)) * cpuOperator + (ist.height + 1) * 50.0 * cpuOperator
                    val total = Math.ceil(tuples * ist.pages / ist.tuples).coerceAtLeast(1.0) * randomPage + (cpuIndexTuple + cpuOperator) * tuples + descent
                    if (bestArm == null || total < bestArm.total) bestArm = Node("Bitmap Index Scan on ${ix.name}", 0.0, total, tuples.toLong(), 0, listOf("Index Cond: ${text(t, arm)}"))
                }
                if (bestArm == null) { arms.clear(); break }
                arms += bestArm; armRows += bestArm.rows
            }
            if (arms.size == or.args.size && on("enable_bitmapscan")) {
                val idxTotal = arms.sumOf { it.total }; val tuples = minOf(armRows, rel.tuples)
                val pages = mackertLohman(tuples, rel.pages)
                val perPage = if (pages >= 2.0) randomPage - (randomPage - seqPage) * Math.sqrt(pages / rel.pages.coerceAtLeast(1.0)) else randomPage
                val total = idxTotal + 0.1 * cpuOperator * tuples + pages * perPage + tuples * (cpuTuple + cpuOperator * or.args.size)
                offer(total, idxTotal, Node("Bitmap Heap Scan on $tn", idxTotal, total, clampRows(rel.tuples * selectivity(t, or, rel)).toLong(), width,
                    listOf("Recheck Cond: ${text(t, or)}"), listOf(Node("BitmapOr", 0.0, idxTotal, tuples.toLong(), 0, emptyList(), arms)), Path("bitmapor", null, listOf(or))))
            }
        }
        // a different way of reading the table that costs nearly the same as the chosen one: the server's pick depends on cost details not reproduced here
        if (refusing() && joinDepth == 0 && wantOrder == null && q.limit == null && minmax == null && widthOverride == null) {
            val scanMargin = System.getProperty("lethe.explain.scanmargin")?.toDoubleOrNull() ?: 0.1
            if (scanMargin > 0.0 && cands.any { c -> c !== best && c.total < 1.0e9 && c.total <= best.total * (1.0 + scanMargin) && c.path?.kind != best.path?.kind }) throw PgException("0A000", "EXPLAIN of a scan whose access path is a close call between two methods is not supported yet")
        }
        var minmaxPlan: Node? = null
        if (minmax != null) {
            val c = cands.filter { it.order.isNotEmpty() && it.order[0] == minmax && it.path?.kind == "index" }.minByOrNull { it.total }
            if (c != null) {
                // 17 drops the `IS NOT NULL` condition on a NOT NULL column (and its per-row cost); 16 prints and charges it
                val mmCol = t.columns[minmax.first]
                val dropNullTest = s.engine.version.isAtLeast17 && mmCol.notNull
                val scanNode = Node(c.head, c.startup, c.total + (if (dropNullTest) 0.0 else cpuOperator * c.rows), c.rows, 4.coerceAtLeast(t.stats[mmCol.name]?.avgWidth ?: avgWidth(mmCol.type)), if (dropNullTest) emptyList() else listOf("Index Cond: (${mmCol.name} IS NOT NULL)"), c.children, c.path, c.order)
                val lim = limitNode(scanNode, 1, 0)
                minmaxPlan = Node("Result", lim.total, lim.total + cpuTuple, 1, scanNode.width, if (s.engine.version.major >= 19) listOf("Replaces: MinMaxAggregate") else emptyList(), listOf(Node(if (s.engine.version.major >= 19) "InitPlan minmax_1" else if (s.engine.version.isAtLeast17) "InitPlan 1" else "InitPlan 1 (returns \$0)", 0.0, -1.0, 0, 0, emptyList(), listOf(lim))))
            }
        }
        val aggCalls = q.items.mapNotNull { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr }.filter { isAgg(it) }
        val hasAgg = aggCalls.isNotEmpty() || q.groupBy.isNotEmpty() || q.distinct
        if (hasAgg) { val plain = planAggregate(q, t, rel, best, rows, quals.size, aggCalls, if (minmax != null) null else wantOrder, widthOverride, cands); return if (minmaxPlan != null && minmaxPlan.total < plain.total) minmaxPlan else plain }
        val limitCount = (q.limit as? Expr.Const)?.takeIf { it.kind == Expr.Const.Kind.INTEGER }?.text?.toLongOrNull()
        val offsetCount = (q.offset as? Expr.Const)?.takeIf { it.kind == Expr.Const.Kind.INTEGER }?.text?.toLongOrNull() ?: 0L
        if (wantOrder == null && q.orderBy.isNotEmpty()) throw PgException("0A000", "EXPLAIN of this ORDER BY is not supported yet")
        // each candidate, sorted if it does not already come out in the wanted order, then limited; the cheapest result wins
        var top: Node? = null
        for (c in cands) {
            var n = c
            if (wantOrder != null) {
                val provides = c.order.size >= wantOrder.size && wantOrder.indices.all { c.order[it] == wantOrder[it] }
                if (!provides) {
                    val k = (0 until minOf(c.order.size, wantOrder.size)).takeWhile { c.order[it] == wantOrder[it] }.size
                    val bound = if (limitCount != null) limitCount + offsetCount else null
                    n = if (k > 0 && on("enable_incremental_sort")) incrementalSortNode(t, c, wantOrder, k, bound, rel) else sortNode(t, c, wantOrder, bound)
                }
            }
            if (limitCount != null) n = limitNode(n, limitCount, offsetCount)
            if (top == null || cheaper(n.total, n.startup, top)) top = n
        }
        return top ?: best
    }

    private val aggNames = setOf("count", "sum", "avg", "min", "max", "bool_and", "bool_or", "every", "string_agg", "array_agg", "stddev", "variance")
    private fun countOps(e: Expr): Int = when (e) { is Expr.Binary -> 1 + countOps(e.left) + countOps(e.right); is Expr.Cast -> countOps(e.arg); is Expr.Call -> 1 + e.args.sumOf { countOps(it) }; else -> 0 }
    private fun isAgg(e: Expr) = e is Expr.Call && e.over == null && e.name.name in aggNames

    private fun aggWidth(t: Table, e: Expr): Int = when ((e as Expr.Call).name.name) {
        "count" -> 8; "sum" -> (e.args.firstOrNull()?.let { colIndex(t, it) }?.let { t.columns[it].type }.let { ty -> if (ty === Int4 || ty === Int8) 8 else if (ty != null && ty.typlen > 0) ty.typlen else 32 }); "avg" -> 32
        "min", "max" -> e.args.firstOrNull()?.let { colIndex(t, it) }?.let { ci -> t.stats[t.columns[ci].name]?.avgWidth ?: avgWidth(t.columns[ci].type) } ?: 8
        else -> 8
    }

    /** `GROUP BY`, `DISTINCT` and plain aggregates: a hash aggregate over the cheapest scan (or a single Aggregate), then the sort and limit of the query on its output. */
    private fun planAggregate(q: S.Select, t: Table, rel: Rel, scan: Node, scanRows: Double, nQuals: Int, aggCalls: List<Expr>, wantOrder: List<Pair<Int, Boolean>>?, widthOverride: Int?, cands: List<Node> = emptyList()): Node {
        val groupCols = if (q.groupBy.isNotEmpty()) q.groupBy.mapNotNull { colIndex(t, it) } else if (q.distinct) q.items.mapNotNull { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr?.let { x -> colIndex(t, x) } } else emptyList()
        val nAggs = aggCalls.size + (q.having?.let { countAggs(it) } ?: 0)
        val inRows = maxOf(scan.rows.toDouble(), 1.0)
        // the scan below only has to produce the columns the aggregate reads
        val needCols = HashSet<Int>().also { n -> n += groupCols; (aggCalls + listOfNotNull(q.having)).forEach { e -> t.columns.indices.forEach { ci -> if (mentions(e, t.columns[ci].name)) n += ci } } }
        val childWidth = needCols.sumOf { ci -> t.stats[t.columns[ci].name]?.avgWidth ?: avgWidth(t.columns[ci].type) }
        val child = Node(scan.head, scan.startup, scan.total, scan.rows, childWidth, scan.details, scan.children, scan.path, scan.order)
        // the distinct values left after the filter: a filtered table shows fewer of them than the whole one
        fun distinctAfterFilter(nd: Double): Double { val n = nd.coerceAtLeast(1.0); return if (inRows >= rel.tuples || rel.tuples <= 0) n else (n * (1 - Math.pow((rel.tuples - inRows) / rel.tuples, rel.tuples / n))).coerceAtLeast(1.0) }
        val groups = if (groupCols.isEmpty()) 1.0 else minOf(inRows, groupCols.fold(1.0) { acc, c -> acc * distinctAfterFilter(nDistinct(t.stats[t.columns[c].name], rel.tuples)) })
        val outWidth = groupCols.sumOf { ci -> t.stats[t.columns[ci].name]?.avgWidth ?: avgWidth(t.columns[ci].type) } + aggCalls.sumOf { aggWidth(t, it) }
        val limitCount = (q.limit as? Expr.Const)?.takeIf { it.kind == Expr.Const.Kind.INTEGER }?.text?.toLongOrNull()
        val offsetCount = (q.offset as? Expr.Const)?.takeIf { it.kind == Expr.Const.Kind.INTEGER }?.text?.toLongOrNull() ?: 0L
        fun finish(n0: Node, sortedByGroup: Boolean): Node {
            var n = n0
            if (wantOrder != null && !(sortedByGroup && wantOrder.size <= groupCols.size && wantOrder.indices.all { wantOrder[it] == (groupCols[it] to false) })) n = sortNode(t, n, wantOrder, if (limitCount != null) limitCount + offsetCount else null)
            if (limitCount != null) n = limitNode(n, limitCount, offsetCount)
            return n
        }
        if (groupCols.isEmpty()) {
            val startup = child.total + cpuOperator * inRows * nAggs
            return finish(Node("Aggregate", startup, startup + cpuTuple, 1, outWidth, emptyList(), listOf(child)), false)
        }
        val details = ArrayList<String>(); details += "Group Key: " + groupCols.joinToString(", ") { t.columns[it].name }
        var outRows = groups
        val havingCost = if (q.having != null) groups * cpuOperator else 0.0
        if (q.having != null) { details += "Filter: ${havingText(t, q.having!!)}"; outRows = clampRows(groups * (1.0 / 3.0)) }
        val perTuple = cpuOperator * inRows * (groupCols.size + nAggs)
        // hashed: the whole input is read before the first group comes out
        val hStart = child.total + perTuple
        var hashed = true
        var result: Node = finish(Node("HashAggregate", hStart, hStart + groups * cpuTuple + havingCost, outRows.toLong(), outWidth, details, listOf(child)), false)
        // grouped on sorted input: an index in group order, or a sort of the cheapest scan; the first group comes out as soon as it has been read
        val groupOrder = groupCols.map { it to false }
        val inputs = cands.filter { c -> c.order.size >= groupOrder.size && groupOrder.indices.all { c.order[it] == groupOrder[it] } }.map { c -> Node(c.head, c.startup, c.total, c.rows, childWidth, c.details, c.children, c.path, c.order) } + sortNode(t, child, groupOrder, null)
        if (on("enable_sort")) for (inp in inputs) {
            val gTotal = inp.total + perTuple + groups * cpuTuple + havingCost
            val agg = Node("GroupAggregate", inp.startup, gTotal, outRows.toLong(), outWidth, details, listOf(inp), order = groupOrder)
            val full = finish(agg, true)
            // costs within 1% of each other count as equal, and then the path that delivers the groups in order is kept (as add_path does)
            fun fuzzyEq(a: Double, b: Double) = a <= b * 1.01 && b <= a * 1.01
            val tie = hashed && fuzzyEq(full.total, result.total) && fuzzyEq(full.startup, result.startup)
            if (cheaper(full.total, full.startup, result) || tie) { result = full; hashed = false }
        }
        return result
    }

    private fun countAggs(e: Expr): Int = when (e) { is Expr.Call -> (if (isAgg(e)) 1 else 0) + e.args.sumOf { countAggs(it) }; is Expr.Binary -> countAggs(e.left) + countAggs(e.right); is Expr.And -> e.args.sumOf { countAggs(it) }; is Expr.Or -> e.args.sumOf { countAggs(it) }; is Expr.Not -> countAggs(e.arg); else -> 0 }

    private fun havingText(t: Table, e: Expr): String = when (e) {
        is Expr.Call -> e.name.name + "(" + (if (e.star) "*" else e.args.joinToString(", ") { operand(t, it, null) }) + ")"
        is Expr.Binary -> "(${havingText(t, e.left)} ${e.op} ${havingText(t, e.right)})"
        is Expr.And -> "(" + e.args.joinToString(" AND ") { havingText(t, it) } + ")"
        is Expr.Const -> constText(e, null)
        else -> text(t, e)
    }

    // ---- joins -----------------------------------------------------------------------------------------------------------------------

    private class JSide(val ref: com.sunbeamforce.lethe.sql.TableRef, val t: Table, val label: String, val rel: Rel)

    /** Two tables joined on an equality: hash, merge or nested loop with an index probe, in either order; the cheapest. Other shapes are not planned yet (null). */
    private var joinDepth = 0
    /** True while EXPLAIN is being planned: the refusals of uncertain plans apply there, never to the planner's other users (the SERIALIZABLE read locks). */
    private var explaining = false
    private fun refusing() = explaining && !ExplainGuard.approximate()
    private fun planJoin(q: S.Select): Node? { joinDepth++; try { return planJoin0(q) } finally { joinDepth-- } }

    private fun planJoin0(q: S.Select): Node? {
        if (q.groupBy.isNotEmpty() || q.having != null || q.distinct || q.setOp != null || q.orderBy.isNotEmpty() || q.limit != null || q.offset != null) return null
        val from = q.from
        val refs: List<com.sunbeamforce.lethe.sql.TableRef>; val onExpr: Expr?
        var outerJoin = false          // a LEFT or RIGHT join: sides[0] is the preserved table, sides[1] the null-extended one (a RIGHT join is a LEFT join of the swapped tables, as the server plans it)
        if (from.size == 2 && from.all { it is com.sunbeamforce.lethe.sql.TableRef }) { refs = from.map { it as com.sunbeamforce.lethe.sql.TableRef }; onExpr = null }
        else { val j = from.singleOrNull() as? com.sunbeamforce.lethe.sql.Join ?: return null
            if (j.type !in setOf(com.sunbeamforce.lethe.sql.JoinType.INNER, com.sunbeamforce.lethe.sql.JoinType.LEFT, com.sunbeamforce.lethe.sql.JoinType.RIGHT) || j.using.isNotEmpty() || j.left !is com.sunbeamforce.lethe.sql.TableRef || j.right !is com.sunbeamforce.lethe.sql.TableRef) return null
            outerJoin = j.type != com.sunbeamforce.lethe.sql.JoinType.INNER
            refs = if (j.type == com.sunbeamforce.lethe.sql.JoinType.RIGHT) listOf(j.right as com.sunbeamforce.lethe.sql.TableRef, j.left as com.sunbeamforce.lethe.sql.TableRef) else listOf(j.left as com.sunbeamforce.lethe.sql.TableRef, j.right as com.sunbeamforce.lethe.sql.TableRef); onExpr = j.on }
        // what the select list may hold: columns, `*`, `t.*` and count(*); an aggregate or an expression would need nodes this planner does not build
        if (q.items.any { it !is com.sunbeamforce.lethe.sql.SelectItem.Star && !((it as com.sunbeamforce.lethe.sql.SelectItem.Item).expr.let { e -> e is Expr.ColumnRef || (e is Expr.Call && e.name.name == "count" && e.star && e.over == null && e.filter == null) }) }) return null
        val sides = refs.map { r -> val tb = s.tableOf(r.name); JSide(r, tb, r.alias ?: tb.name, relOf(tb)) }
        fun sideOf(c: Expr.ColumnRef): Int = if (c.qualifier != null) sides.indexOfFirst { it.label == c.qualifier } else sides.indexOfFirst { sd -> sd.t.columns.any { it.name == c.name } }
        fun sidesIn(e: Expr): Set<Int> { val out = HashSet<Int>(); AstWalk.visit(e) { n, _ -> if (n is Expr.ColumnRef) sideOf(n).let { i -> if (i >= 0) out += i } }; return out }
        val conds = conjuncts(onExpr) + conjuncts(q.where)
        val joinCond = (if (outerJoin) conjuncts(onExpr) else conds).firstOrNull { c -> c is Expr.Binary && c.op == "=" && c.left is Expr.ColumnRef && c.right is Expr.ColumnRef && sidesIn(c).size == 2 } as Expr.Binary? ?: return null
        if (outerJoin) {
            // an ON condition on the preserved table stays at the join (a Join Filter), a WHERE condition on the null-extended table turns the join into an inner join or stays at the join: neither is modelled
            if (conjuncts(onExpr).any { it !== joinCond && sidesIn(it) != setOf(1) }) return null
            if (conjuncts(q.where).any { sidesIn(it) != setOf(0) }) return null
        }
        var others = conds.filter { it !== joinCond }
        // an equality with a constant on one join column holds for the other too (the join condition then adds nothing)
        val colAx = joinCond.left as Expr.ColumnRef; val colBx = joinCond.right as Expr.ColumnRef
        fun constEq(c: Expr, col: Expr.ColumnRef): Expr.Const? = (c as? Expr.Binary)?.takeIf { it.op == "=" }?.let { b -> if (b.left is Expr.ColumnRef && b.right is Expr.Const && (b.left as Expr.ColumnRef).name == col.name && sideOf(b.left as Expr.ColumnRef) == sideOf(col)) b.right as Expr.Const else null }
        val kA = others.firstNotNullOfOrNull { constEq(it, colAx) }; val kB = others.firstNotNullOfOrNull { constEq(it, colBx) }
        val derived = ArrayList<Expr>()
        if (kA != null && kB == null) derived += Expr.Binary("=", colBx, kA) else if (kB != null && kA == null) derived += Expr.Binary("=", colAx, kB)
        if (outerJoin && (kA != null || kB != null)) return null
        val crossOnly = derived.isNotEmpty() || (kA != null && kB != null)
        others = others + derived
        if (others.any { sidesIn(it).size != 1 }) return null
        val colA = joinCond.left as Expr.ColumnRef; val colB = joinCond.right as Expr.ColumnRef
        val (cA, cB) = if (sideOf(colA) == 0) colA to colB else colB to colA          // cA belongs to sides[0]
        val ciA = sides[0].t.columnIndex(cA.name); val ciB = sides[1].t.columnIndex(cB.name)
        val star = q.items.any { it is com.sunbeamforce.lethe.sql.SelectItem.Star }
        val countOnly = q.items.size == 1 && (q.items[0] as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr.let { it is Expr.Call && it.name.name == "count" && it.star }
        fun needed(i: Int): List<Int> {
            val sd = sides[i]; val out = LinkedHashSet<Int>()
            // `*` is every column of both tables, `a.*` the columns of that table
            val starred = q.items.any { it is com.sunbeamforce.lethe.sql.SelectItem.Star && (it.qualifier == null || it.qualifier == sd.label) }
            if (starred) sd.t.columns.indices.forEach { out += it }
            q.items.forEach { it0 -> (it0 as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr?.let { e -> AstWalk.visit(e) { n, _ -> if (n is Expr.ColumnRef && sideOf(n) == i) out += sd.t.columnIndex(n.name) } } }
            return out.toList().sorted()
        }
        fun quals(i: Int) = others.filter { sidesIn(it).single() == i }.map { e -> unqualify(e) }
        fun scanSide(i: Int, extraCols: List<Int>, order: List<Pair<Int, Boolean>>? = null, param: Pair<Int, String>? = null, loops: Double = 1.0): Node {
            val sd = sides[i]
            val cols = (if (countOnly) emptyList() else needed(i)) + extraCols
            val items = cols.distinct().map { ci -> com.sunbeamforce.lethe.sql.SelectItem.Item(Expr.ColumnRef(null, sd.t.columns[ci].name), null) as com.sunbeamforce.lethe.sql.SelectItem }
            val qs = quals(i) + (if (param != null) listOf(Expr.Binary("=", Expr.ColumnRef(null, sd.t.columns[param.first].name), Expr.Const(Expr.Const.Kind.INTEGER, "@@P@@"))) else emptyList())
            val sel = S.Select(items = items.ifEmpty { listOf(com.sunbeamforce.lethe.sql.SelectItem.Item(Expr.Const(Expr.Const.Kind.INTEGER, "1"), null)) }, from = listOf(com.sunbeamforce.lethe.sql.TableRef(sd.ref.name, sd.ref.alias)), where = if (qs.isEmpty()) null else if (qs.size == 1) qs[0] else Expr.And(qs),
                orderBy = order?.map { (ci, d) -> com.sunbeamforce.lethe.sql.OrderBy(Expr.ColumnRef(null, sd.t.columns[ci].name), d, null) } ?: emptyList(), limit = null, offset = null)
            val saved = loopCount
            loopCount = if (param != null) maxOf(loops, 1.0) else 1.0
            val n = try { planSelect(sel) } finally { loopCount = saved }
            return if (param == null) n else patchParam(n, param.second, sideOf(joinCond.left as Expr.ColumnRef) != i)
        }
        // join removal: a left join to a unique key whose table is not used anywhere above the join is not executed at all
        if (outerJoin && needed(1).isEmpty() && sides[1].t.constraints.any { it.columns == listOf(ciB) && it.keyExprs == null && it.where == null } && sides[0].label != sides[1].label) {
            val items0 = q.items.map { it0 -> if (it0 is com.sunbeamforce.lethe.sql.SelectItem.Star) com.sunbeamforce.lethe.sql.SelectItem.Star(null) else (it0 as com.sunbeamforce.lethe.sql.SelectItem.Item).let { i2 -> com.sunbeamforce.lethe.sql.SelectItem.Item(unqualify(i2.expr), i2.alias) } }
            val qs0 = quals(0)
            val savedDepth = joinDepth; joinDepth = 0          // what is left is a plain scan: the close-call rule for scans applies to it
            try { return planSelect(S.Select(items = items0, from = listOf(com.sunbeamforce.lethe.sql.TableRef(sides[0].ref.name, sides[0].ref.alias)), where = if (qs0.isEmpty()) null else if (qs0.size == 1) qs0[0] else Expr.And(qs0), orderBy = emptyList(), limit = null, offset = null)) } finally { joinDepth = savedDepth }
        }
        val nd = { i: Int, ci: Int, rows: Double -> restrictedDistinct(sides[i], ci, rows) }
        val scans = listOf(scanSide(0, listOf(ciA)), scanSide(1, listOf(ciB)))
        val rowsA = maxOf(scans[0].rows.toDouble(), 1.0); val rowsB = maxOf(scans[1].rows.toDouble(), 1.0)
        val nfA = sides[0].t.stats[sides[0].t.columns[ciA].name]?.nullFrac?.toDouble() ?: 0.0; val nfB = sides[1].t.stats[sides[1].t.columns[ciB].name]?.nullFrac?.toDouble() ?: 0.0
        val joinSel = (1.0 - nfA) * (1.0 - nfB) / maxOf(nd(0, ciA, rowsA), nd(1, ciB, rowsB), 1.0)
        val matchedRows = clampRows(rowsA * rowsB * joinSel)          // the rows that find a partner: what a hash or merge join pays its per-row output cost on
        val joinRows = matchedRows.let { if (outerJoin) maxOf(it, rowsA) else it }          // an outer join returns every row of the preserved table at least once
        val outWidth = if (countOnly) 0 else (0..1).sumOf { i -> needed(i).sumOf { ci -> sides[i].t.stats[sides[i].t.columns[ci].name]?.avgWidth ?: avgWidth(sides[i].t.columns[ci].type) } }
        val colName = { i: Int, ci: Int -> "${sides[i].label}.${sides[i].t.columns[ci].name}" }
        var best: Node? = null
        val offered = ArrayList<Node>()
        // candidates are pruned like add_path does: a path costing within 1% of another and delivering no better order is dropped, the one that came first (the written join order) staying
        val survivors = ArrayList<Node>()
        fun offer(n: Node) {
            offered += n
            // the two orders of one merge join cost nearly the same on the server (measured: the table written first stays the outer one unless the other order is much cheaper)
            fun fuzz(a: Node, b: Node) = if (sortedOut(a) && sortedOut(b)) 1.10 else 1.01
            // of two orders of one merge join, the one that reads the outer input in key order straight from an index (the sort, if any, on the inner side) wins the tie
            fun outerNeedsSort(m: Node) = m.children.firstOrNull()?.head?.startsWith("Sort") == true
            val mirrorBetter = survivors.firstOrNull { o -> sortedOut(o) && sortedOut(n) && o.total <= n.total * 1.10 && n.total <= o.total * 1.10 && outerNeedsSort(o) && !outerNeedsSort(n) }
            if (mirrorBetter != null) { survivors.remove(mirrorBetter); survivors += n; best = survivors.minByOrNull { it.total }; return }
            if (survivors.any { o -> o.total <= n.total * fuzz(o, n) && (sortedOut(o) || !sortedOut(n)) }) return
            survivors.removeAll { o -> n.total * fuzz(o, n) < o.total && (sortedOut(n) || !sortedOut(o)) }
            survivors += n
            best = survivors.minByOrNull { it.total }          // the cheapest of what is left
        }
        for (oi in 0..1) {
            val ii = 1 - oi
            val jn = { base: String -> if (!outerJoin) base else when (base) { "Hash Join" -> if (oi == 0) "Hash Left Join" else "Hash Right Join"; "Merge Join" -> if (oi == 0) "Merge Left Join" else "Merge Right Join"; else -> "Nested Loop Left Join" } }
            if (crossOnly) { val outer = scans[oi]; val inner = scans[ii]; val O = maxOf(outer.rows.toDouble(), 1.0)
                val rows = clampRows(maxOf(outer.rows.toDouble(), 1.0) * maxOf(inner.rows.toDouble(), 1.0) * joinSel0(sides, ciA, ciB, outer, inner))
                offer(Node("Nested Loop", outer.startup + inner.startup, outer.total + O * inner.total + cpuTuple * rows, rows.toLong(), outWidth, emptyList(), listOf(outer, inner))); continue }
            val oc = if (oi == 0) ciA else ciB; val ic = if (ii == 0) ciA else ciB
            val outer = scans[oi]; val inner = scans[ii]
            val O = maxOf(outer.rows.toDouble(), 1.0); val I = maxOf(inner.rows.toDouble(), 1.0)
            val cond = "${colName(oi, oc)} = ${colName(ii, ic)}"
            // hash join: the inner is hashed first
            run {
                val bs = 1.0 / maxOf(nd(ii, ic, I), 1.0)
                val startup = outer.startup + inner.total + (cpuOperator + cpuTuple) * I
                val innerUnique = sides[ii].t.constraints.any { it.columns == listOf(ic) && it.keyExprs == null && it.where == null }
                val perRow = if (innerUnique) cpuOperator * (0.06 * O + 4.7 * maxOf(0.0, matchedRows - I) / I) else cpuOperator * O * maxOf(1.0, Math.rint(I * bs)) * 0.5 + cpuTuple * matchedRows          // a unique inner stops at its one match: the output is not charged by row
                val total = startup + (outer.total - outer.startup) + cpuOperator * O + perRow + (if (on("enable_hashjoin")) 0.0 else disabled)
                offer(Node(jn("Hash Join"), startup, total, joinRows.toLong(), outWidth, listOf("Hash Cond: ($cond)"), listOf(outer, Node("Hash", inner.total, inner.total, inner.rows, inner.width, emptyList(), listOf(inner)))))
            }
            // merge join: both inputs in key order; each is read only as far as the other one's keys reach. An input is either an index in key order or a sort of the cheapest scan.
            run {          // merge joins exist with either table outside (Merge Left Join, Merge Right Join); nested loop left joins only with the preserved table outside
                fun inputs(i: Int, c: Int): List<Node> {
                    val sorted = qualifySort(scanSide(i, listOf(c), listOf(c to false)), sides[i].label)
                    val saved = s.settings["enable_sort"]; s.settings["enable_sort"] = "off"
                    val viaIndex = try { scanSide(i, listOf(c), listOf(c to false)) } finally { if (saved == null) s.settings.remove("enable_sort") else s.settings["enable_sort"] = saved }
                    return if (viaIndex.total < 1.0e9 && viaIndex.head != sorted.head) listOf(sorted, viaIndex) else listOf(sorted)
                }
                val fo = if (outerJoin && oi == 0) 1.0 else reach(sides[oi], oc, sides[ii], ic); val fi = if (outerJoin && oi == 1) 1.0 else reach(sides[ii], ic, sides[oi], oc)          // every row of the preserved input is read, even past the other side's last key
                for (so in inputs(oi, oc)) for (si in inputs(ii, ic)) {
                    val startup = so.startup + si.startup
                    val Oo = maxOf(so.rows.toDouble(), 1.0); val Ii = maxOf(si.rows.toDouble(), 1.0)
                    val rescan = maxOf(0.0, matchedRows - Ii * fi)
                    val total = startup + (so.total - so.startup) * fo + (si.total - si.startup) * fi + cpuOperator * (Oo * fo + Ii * fi) + 2.0 * cpuOperator * rescan + cpuTuple * matchedRows + (if (on("enable_mergejoin")) 0.0 else disabled)
                    // the server's merge costs favour the larger input as the outer one by a hair (its rescan and skip accounting is not reproduced; this is that effect, measured)
                    val bias = if (System.getProperty("lethe.explain.bias") != null || refusing()) 1.0 else if (Oo < Ii) 1.08 else 1.0
                    offer(Node(jn("Merge Join"), startup, startup + (total - startup) * bias, joinRows.toLong(), outWidth, listOf("Merge Cond: ($cond)"), listOf(so, si)))
                }
            }
            // nested loop: the inner side probed through an index with the outer row's key
            if (on("enable_nestloop") && (!outerJoin || oi == 0)) {
                val probe = scanSide(ii, listOf(ic), null, ic to "${sides[oi].label}.${sides[oi].t.columns[oc].name}", O)
                val startup = outer.startup + probe.startup
                val total = outer.total + O * probe.total + cpuTuple * joinRows
                offer(Node(jn("Nested Loop"), startup, total, joinRows.toLong(), outWidth, emptyList(), listOf(outer, probe)))
            }
        }
        val join = best ?: return null
        // two different plans that cost nearly the same: which one the server picks depends on details of its cost formulas that are not reproduced, so say so instead of guessing
        if (refusing() && join.head.startsWith("Nested Loop") && join.children.getOrNull(1)?.let { inn -> inn.path?.kind == "seq" && inn.details.any { d -> sides.any { sd -> d.contains(sd.label + ".") } } } == true) throw PgException("0A000", "EXPLAIN of a nested loop over an unindexed inner scan is not supported yet")
        if (refusing()) {
            val margin = (System.getProperty("lethe.explain.margin")?.toDoubleOrNull() ?: 0.02)
            val pick = join.total
            // the two orders of a hash join (which input is hashed) are costed by formulas whose error is larger than the gap between them unless one clearly wins
            val hashMargin = System.getProperty("lethe.explain.hashmargin")?.toDoubleOrNull() ?: 0.5
            if (join.head.startsWith("Hash ") && offered.any { it !== join && it.head == join.head && it.total < 1.0e9 && it.total <= pick * (1.0 + hashMargin) && !samePlan(it, join) }) throw PgException("0A000", "EXPLAIN of a hash join whose two orders cost nearly the same is not supported yet")
            if (offered.any { it !== join && it.total < 1.0e9 && it.total <= pick * (1.0 + margin) && !samePlan(it, join) && !(sortedOut(it) && sortedOut(join)) }) throw PgException("0A000", "EXPLAIN of a join whose plan is a close call between two methods or two orders is not supported yet")
        }
        // an index probe repeated for the same outer key is cached by the server (Memoize); when that would make the probing join about as cheap as the chosen plan, the plan cannot be told apart here
        if (refusing()) for (oi in 0..1) {
            if (outerJoin && oi != 0) continue
            val ii = 1 - oi; val oc = if (oi == 0) ciA else ciB; val ic = if (ii == 0) ciA else ciB
            val outer = scans[oi]; val O = maxOf(outer.rows.toDouble(), 1.0); val d = minOf(O, nd(oi, oc, O).coerceAtLeast(1.0))
            if (d >= O * 0.6 || !on("enable_nestloop")) continue
            val probe = scanSide(ii, listOf(ic), null, ic to "${sides[oi].label}.${sides[oi].t.columns[oc].name}", O)
            if (probe.path?.kind == "seq") continue
            val memo = outer.total + d * probe.total + O * (cpuTuple + cpuOperator) + cpuTuple * joinRows
            if (System.getProperty("lethe.explain.debug") != null) System.err.println("MEMO oi=$oi O=$O d=$d memo=$memo join=${join.total} probe=${probe.head}/${probe.total}")
            if (memo <= join.total * (System.getProperty("lethe.explain.memo")?.toDoubleOrNull() ?: 1.0)) throw PgException("0A000", "EXPLAIN of a join that the server may answer with a cached index probe (Memoize) is not supported yet")
        }
        if (System.getProperty("lethe.explain.debug") != null) {
            val mirror = offered.filter { it !== join && it.head == join.head && !samePlan(it, join) }.minByOrNull { it.total }
            System.err.println("JOINDBG ${join.head} total=${join.total} mirror=${mirror?.total} ratio=${mirror?.let { it.total / join.total }} q=${q.from.size}")
        }
        if (countOnly) { val st = join.total + cpuOperator * join.rows; return Node("Aggregate", st, st + cpuTuple, 1, 8, emptyList(), listOf(join)) }
        return join
    }

    private fun sortedOut(n: Node) = n.head.startsWith("Merge ")

    private fun samePlan(a: Node, b: Node): Boolean = render(a, false) == render(b, false)

    private fun joinSel0(sides: List<JSide>, ciA: Int, ciB: Int, o: Node, i: Node): Double = 1.0

    /** The fraction of [outer]'s rows a merge reads before [inner]'s largest key is passed: the rows with a key up to it. */
    private fun reach(outer: JSide, oc: Int, inner: JSide, ic: Int): Double {
        val st = inner.t.stats[inner.t.columns[ic].name] ?: return 1.0
        val top = (st.mcvValues + st.histogram).filterNotNull().maxWithOrNull { a, b -> TypeSupport.compare(a, b) } ?: return 1.0
        val frac = ltSel(outer.t, oc, top, true, outer.rel) + (outer.t.stats[outer.t.columns[oc].name]?.nullFrac?.toDouble() ?: 0.0)
        return frac.coerceIn(0.0, 1.0)
    }

    /** The number of distinct join-column values left after a restriction kept [rows] of the table's rows. */
    private fun restrictedDistinct(sd: JSide, ci: Int, rows: Double): Double {
        val nd = nDistinct(sd.t.stats[sd.t.columns[ci].name], sd.rel.tuples).coerceAtLeast(1.0)
        if (rows >= sd.rel.tuples) return nd
        return nd * (1.0 - Math.pow(1.0 - rows / sd.rel.tuples, sd.rel.tuples / nd))
    }

    /** A condition on one table as the scan prints it: without the table name in front of its columns. */
    private fun unqualify(e: Expr): Expr = when (e) {
        is Expr.ColumnRef -> Expr.ColumnRef(null, e.name)
        is Expr.Binary -> Expr.Binary(e.op, unqualify(e.left), unqualify(e.right))
        is Expr.And -> Expr.And(e.args.map { unqualify(it) }); is Expr.Or -> Expr.Or(e.args.map { unqualify(it) }); is Expr.Not -> Expr.Not(unqualify(e.arg))
        is Expr.IsNull -> Expr.IsNull(unqualify(e.arg), e.negated)
        is Expr.In -> Expr.In(unqualify(e.arg), e.values, e.negated)
        else -> e
    }

    /** A sort inside a join prints its key with the table name. */
    private fun qualifySort(n: Node, label: String): Node =
        if (n.head == "Sort" || n.head == "Incremental Sort") Node(n.head, n.startup, n.total, n.rows, n.width, n.details.map { d -> if (d.startsWith("Sort Key: ")) "Sort Key: " + d.removePrefix("Sort Key: ").split(", ").joinToString(", ") { k -> "$label.$k" } else d }, n.children, n.path, n.order) else n

    /** The inner scan of a nested loop, with the outer column named in its index condition. */
    private fun patchParam(n: Node, outerCol: String, outerFirst: Boolean = false): Node = Node(n.head, n.startup, n.total, n.rows, n.width, n.details.map { d -> (if (outerFirst && d.startsWith("Recheck Cond:")) Regex("""\((\w+) = @@P@@\)""").replace(d, "(@@P@@ = $1)") else d).replace("@@P@@", outerCol) }, n.children.map { patchParam(it, outerCol, outerFirst) }, n.path, n.order)

    private fun incrementalSortNode(t: Table, child: Node, order: List<Pair<Int, Boolean>>, presorted: Int, bound: Long?, rel: Rel): Node {
        val tuples = maxOf(child.rows.toDouble(), 2.0); val cmp = 2.0 * cpuOperator
        var groups = 1.0
        for (i in 0 until presorted) groups *= nDistinct(t.stats[t.columns[order[i].first].name], rel.tuples).coerceAtLeast(1.0)
        groups = minOf(groups, tuples).coerceAtLeast(1.0)
        val gt = tuples / groups
        val gs = if (bound != null && gt > 2.0 * bound) cmp * gt * (Math.log(2.0 * bound) / Math.log(2.0)) else cmp * gt * (Math.log(maxOf(gt, 2.0)) / Math.log(2.0))
        val gr = cpuOperator * gt
        val startup = child.startup + (child.total - child.startup) / groups + gs
        val total = child.total + groups * (gs + gr + 2.0 * cpuTuple) + tuples * cpuTuple
        val key = order.joinToString(", ") { (ci, desc) -> t.columns[ci].name + if (desc) " DESC" else "" }
        val pre = order.take(presorted).joinToString(", ") { (ci, desc) -> t.columns[ci].name + if (desc) " DESC" else "" }
        return Node("Incremental Sort", startup, total, child.rows, child.width, listOf("Sort Key: $key", "Presorted Key: $pre"), listOf(child), order = order)
    }

    private fun sortNode(t: Table, child: Node, order: List<Pair<Int, Boolean>>, bound: Long?): Node {
        val tuples = maxOf(child.rows.toDouble(), 2.0)
        val cmp = 2.0 * cpuOperator
        val outputTuples = if (bound != null && bound < tuples) bound.toDouble() else tuples
        val startup = child.total + (if (bound != null && tuples > 2 * outputTuples) cmp * tuples * (Math.log(2.0 * outputTuples) / Math.log(2.0)) else cmp * tuples * (Math.log(tuples) / Math.log(2.0))) + (if (on("enable_sort")) 0.0 else disabled)
        val total = startup + cpuOperator * tuples
        val key = order.joinToString(", ") { (ci, desc) -> t.columns[ci].name + if (desc) " DESC" else "" }
        return Node("Sort", startup, total, child.rows, child.width, listOf("Sort Key: $key"), listOf(child), order = order)
    }

    private fun limitNode(child: Node, count: Long, offset: Long): Node {
        val rows = maxOf(child.rows.toDouble(), 1.0)
        val startup = child.startup + (child.total - child.startup) * offset / rows
        val total = child.startup + (child.total - child.startup) * minOf(1.0, (offset + count) / rows)
        return Node("Limit", startup, maxOf(total, startup), maxOf(0L, minOf(count, child.rows - offset)), child.width, emptyList(), listOf(child), order = child.order)
    }

    /** A path replaces the best one when it is cheaper by more than 1%; within 1% the one that starts producing rows sooner wins (the planner's fuzz factor). */
    private fun cheaper(total: Double, startup: Double, best: Node): Boolean = dbg(total, startup, best) || total < best.total * 0.99 || (total <= best.total * 1.01 && startup <= best.startup + 1e-9 && total >= best.total * 0.99)

    private fun mentions(e: Expr, name: String): Boolean = when (e) {
        is Expr.ColumnRef -> e.name == name
        is Expr.Const -> false
        is Expr.Binary -> mentions(e.left, name) || mentions(e.right, name)
        is Expr.And -> e.args.any { mentions(it, name) }; is Expr.Or -> e.args.any { mentions(it, name) }; is Expr.Not -> mentions(e.arg, name)
        is Expr.IsNull -> mentions(e.arg, name); is Expr.In -> mentions(e.arg, name) || e.values.any { mentions(it, name) }
        is Expr.Call -> e.args.any { mentions(it, name) }
        is Expr.Cast -> mentions(e.arg, name)
        else -> true
    }

    private fun idxText(t: Table, used: List<Expr>): String {
        val parts = used.map { u -> if (u is Expr.Like) { val pre = likePrefix(u)!!; val c = operand(t, u.arg, null); "((${c} >= ${constText(Expr.Const(Expr.Const.Kind.STRING, pre), Text)}) AND (${c} < ${constText(Expr.Const(Expr.Const.Kind.STRING, pre.dropLast(1) + (pre.last() + 1)), Text)}))" } else text(t, u) }
        return if (parts.size == 1) parts[0] else "(" + parts.joinToString(" AND ") + ")"
    }

    private fun dbg(total: Double, startup: Double, best: Node): Boolean { if (System.getProperty("lethe.planner.debug") != null) System.err.println("PLANNER candidate total=$total startup=$startup best=${best.head} ${best.total}"); return false }

    private fun isEq(e: Expr) = (e is Expr.Binary && e.op == "=") || (e is Expr.In && !e.negated) || (e is Expr.IsNull && !e.negated)
    private fun usesColumn(t: Table, e: Expr, col: Int): Boolean = when (e) {
        is Expr.Binary -> e.op in setOf("=", "<", "<=", ">", ">=") && ((colIndex(t, e.left) == col && colIndex(t, e.right) == null) || (colIndex(t, e.right) == col && colIndex(t, e.left) == null))
        is Expr.In -> !e.negated && colIndex(t, e.arg) == col
        is Expr.IsNull -> colIndex(t, e.arg) == col
        is Expr.Like -> !e.negated && !e.caseInsensitive && colIndex(t, e.arg) == col && likePrefix(e) != null
        else -> false
    }

    /** The fixed text a LIKE pattern starts with, when there is one: the index can then be asked for the range from it up to its successor. */
    private fun likePrefix(e: Expr.Like): String? {
        val c = e.pattern as? Expr.Const ?: return null
        if (c.kind != Expr.Const.Kind.STRING) return null
        val p = c.text ?: return null
        val prefix = p.takeWhile { it != '%' && it != '_' && it != '\\' }
        return prefix.ifEmpty { null }
    }
    private fun joined(es: List<Expr>): Expr = if (es.size == 1) es[0] else Expr.And(es)

    // ---- text ------------------------------------------------------------------------------------------------------------------------

    private fun text(t: Table, e: Expr): String = when (e) {
        is Expr.And -> "(" + e.args.joinToString(" AND ") { text(t, it) } + ")"
        is Expr.Or -> "(" + e.args.joinToString(" OR ") { text(t, it).let { x -> if (x.startsWith("(") || Regex("[a-z_][a-z_0-9]*").matches(x)) x else "($x)" } } + ")"
        is Expr.Binary -> ExplainGuard.boolText(e) ?: "(${operand(t, e.left, e.right)} ${e.op} ${operand(t, e.right, e.left)})"
        is Expr.IsNull -> "(${(e.arg as? Expr.ColumnRef)?.name ?: operand(t, e.arg, null)} IS ${if (e.negated) "NOT " else ""}NULL)"
        is Expr.Like -> "(${operand(t, e.arg, null)} ${if (e.negated) "!~~" else "~~"}${if (e.caseInsensitive) "*" else ""} ${operand(t, e.pattern, e.arg)})"
        is Expr.In -> { val ci = colIndex(t, e.arg); val type = ci?.let { t.columns[it].type }; "(${operand(t, e.arg, null)} = ANY ('{${e.values.joinToString(",") { (it as? Expr.Const)?.text ?: "?" }}}'::${type?.let { arrayName(it) } ?: "text[]"}))" }
        else -> Deparse.expr(e)
    }
    private fun arrayName(t: PgType) = (when (t) { Int4 -> "integer"; Int8 -> "bigint"; Int2 -> "integer"; Text -> "text"; is VarcharType -> "text"; else -> TypeSupport.display(t) }) + "[]"
    private fun operand(t: Table, e: Expr, against: Expr?): String = when (e) {
        is Expr.ColumnRef -> if (colIndex(t, e)?.let { t.columns[it].type } is VarcharType) "(${e.name})::text" else e.name          // a varchar column is compared as text
        is Expr.Const -> constText(e, against?.let { colIndex(t, it) }?.let { t.columns[it].type })
        else -> Deparse.expr(e)
    }
    private fun constText(c: Expr.Const, colType: PgType?): String = when (c.kind) {
        Expr.Const.Kind.STRING -> "'${c.text!!.replace("'", "''")}'" + (if (colType == null || colType === Text) "::text" else if (colType is VarcharType) "::text" else if (colType is Date) "::date" else if (colType is Timestamp) "::timestamp without time zone" else "")
        Expr.Const.Kind.NULL -> "NULL"
        Expr.Const.Kind.INTEGER -> if (colType is NumericType) "'${c.text}'::numeric" else c.text ?: "NULL"          // an integer compared with a numeric column is folded to a numeric constant
        else -> c.text ?: "NULL"
    }

    private fun render(n: Node, costs: Boolean): List<String> {
        val out = ArrayList<String>()
        fun f(x: Double) = java.math.BigDecimal(x).setScale(2, java.math.RoundingMode.HALF_EVEN).toPlainString()
        // [arrow] is the column the child's "->" starts at; its details sit six columns in, and its own children's arrows start there
        fun walk(node: Node, arrow: Int?) {
            val isInit = node.head.startsWith("InitPlan")
            val headPad = if (arrow == null) "" else if (isInit) " ".repeat(arrow) else " ".repeat(arrow) + "->  "
            val detailPad = " ".repeat(if (arrow == null) 2 else arrow + 6)
            out += headPad + node.head + (if (costs && node.total >= 0 && !isInit) "  (cost=${f(node.startup)}..${f(node.total)} rows=${node.rows} width=${node.width})" else "")
            for (d in node.details) out += detailPad + d
            for (c in node.children) walk(c, if (isInit) (arrow ?: 0) + 2 else if (arrow == null) 2 else arrow + 6)
        }
        walk(n, null)
        return out
    }
}
