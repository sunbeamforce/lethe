// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.LockMode
import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.storage.Snapshot
import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.*
import com.sunbeamforce.lethe.sql.Statement as S

/** SELECT: FROM (tables and joins), WHERE, GROUP BY / aggregates / HAVING, DISTINCT, ORDER BY, LIMIT / OFFSET, and VALUES lists. */
internal class Queries(private val s: EngineSession, private val dml: Dml) {

    class QueryPlan(val columns: List<ColumnInfo>, val run: (EvalContext, Snapshot) -> List<Array<Any?>>)
    /** A plain base-table read: the table and the filters already applied to it, so a join can fetch matching rows through an index instead of reading everything. */
    internal class BaseScan(val table: Table, val filters: List<Bound>)
    internal class FromPlan(val scope: Scope, val base: BaseScan? = null, val rows: (EvalContext, Snapshot) -> List<Array<Any?>>)

    companion object {
        /** Runs the data-modifying WITH queries once, before the statement that reads their RETURNING rows. */
        internal fun runModifying(pending: List<Pair<WorkTable, Dml.DmlPlan>>, ctx: EvalContext) {
            for ((work, plan) in pending) work.rows = (plan.run(ctx) as? Result.Rows)?.rows ?: emptyList()
        }

        fun scopeOf(t: Relation, alias: String?): Scope = Scope(t.columns.mapIndexed { i, c -> ScopeColumn(alias ?: t.name, c.name, c.type, i, collation = c.collation ?: if (t is VirtualRelation && TypeSupport.isTextLike(c.type)) "C" else null) })

        private fun label(e: Expr): String = when (e) {
            is Expr.ColumnRef -> e.name
            is Expr.Call -> e.name.name
            is Expr.Cast -> if (e.arg is Expr.ColumnRef || e.arg is Expr.Cast) label(e.arg) else e.type.name
            is Expr.Coalesce -> "coalesce"
            else -> "?column?"
        }

        /** The select/RETURNING list with `*` expanded: output name and bound expression. */
        fun expandItems(items: List<SelectItem>, scope: Scope, a: Analyzer): List<Pair<String, Bound>> = items.flatMap { item ->
            when (item) {
                is SelectItem.Star -> starColumns(item, scope).map { it.name to (BColumn(it.index, it.type, it.name) as Bound) }
                is SelectItem.Item -> if (item.expr is Expr.FieldStar) fieldStar(item.expr as Expr.FieldStar, scope, a) else listOf((item.alias ?: label(item.expr)) to a.shown(a.defaultType(a.bind(item.expr, scope))))
            }
        }

        /** `(expr).*`: one output column per field of the composite value. */
        private fun fieldStar(e: Expr.FieldStar, scope: Scope, a: Analyzer): List<Pair<String, Bound>> {
            val rt = a.bind(e.arg, scope).type as? RecordType ?: throw PgException("42809", "type ${TypeSupport.display(a.bind(e.arg, scope).type)} is not composite")
            return rt.fields.map { (n, _) -> n to a.defaultType(a.bind(Expr.FieldSelect(e.arg, n), scope)) }
        }

        private fun starColumns(item: SelectItem.Star, scope: Scope): List<ScopeColumn> = scope.columns.filter { (!it.hidden || (it.pseudo && item.qualifier == it.qualifier && it.name != OLD_NEW_PRESENT)) && (item.qualifier == null || it.qualifier == item.qualifier) }.also {
            if (it.isEmpty()) throw PgException(if (item.qualifier == null) SqlState.SYNTAX_ERROR else SqlState.UNDEFINED_TABLE, if (item.qualifier == null) "SELECT * with no tables specified is not valid" else "missing FROM-clause entry for table \"${item.qualifier}\"")
        }

        private val srfNames = setOf("generate_series", "unnest", "_pg_expandarray", "pg_listening_channels", "pg_partition_ancestors", "pg_options_to_table", "regexp_matches", "regexp_split_to_table", "aclexplode", "string_to_table", "generate_subscripts", "skeys", "svals") + JsonOps.srfNames
        /** A call of a user-defined function that returns a set. */
        internal fun isUserSrf(e: Expr.Call): Boolean = e.over == null && (PlScopes.session.get()?.db?.functionsNamed(e.name.schema ?: "public", e.name.name)?.any { it.returnKind == ReturnKind.SET_SCALAR || it.returnKind == ReturnKind.SET_ROWS } ?: false)
        private fun containsSrf(e: Expr): Boolean = when (e) {
            is Expr.Call -> e.name.name in srfNames || isUserSrf(e) || e.args.any(::containsSrf)
            is Expr.FieldSelect -> containsSrf(e.arg); is Expr.Binary -> containsSrf(e.left) || containsSrf(e.right); is Expr.Cast -> containsSrf(e.arg)
            is Expr.IsNull -> containsSrf(e.arg); is Expr.Not -> containsSrf(e.arg); is Expr.Unary -> containsSrf(e.arg); is Expr.Coalesce -> e.args.any(::containsSrf)
            is Expr.And -> e.args.any(::containsSrf); is Expr.Or -> e.args.any(::containsSrf)
            else -> false
        }

        private fun containsWindow(e: Expr): Boolean = when (e) {
            is Expr.Call -> e.over != null || e.args.any(::containsWindow)
            is Expr.Binary -> containsWindow(e.left) || containsWindow(e.right); is Expr.Unary -> containsWindow(e.arg); is Expr.Cast -> containsWindow(e.arg)
            is Expr.Coalesce -> e.args.any(::containsWindow); is Expr.Case -> e.whens.any { containsWindow(it.first) || containsWindow(it.second) } || (e.default?.let(::containsWindow) ?: false)
            else -> false
        }

        private fun containsAggregate(e: Expr): Boolean = when (e) {
            is Expr.Call -> (e.over == null && (e.star || e.withinGroup || Aggregates.isAggregate(e.name.name))) || e.args.any(::containsAggregate)
            is Expr.Binary -> containsAggregate(e.left) || containsAggregate(e.right)
            is Expr.Unary -> containsAggregate(e.arg); is Expr.Not -> containsAggregate(e.arg); is Expr.IsNull -> containsAggregate(e.arg); is Expr.Cast -> containsAggregate(e.arg)
            is Expr.And -> e.args.any(::containsAggregate); is Expr.Or -> e.args.any(::containsAggregate); is Expr.Coalesce -> e.args.any(::containsAggregate)
            is Expr.In -> containsAggregate(e.arg) || e.values.any(::containsAggregate); is Expr.Like -> containsAggregate(e.arg) || containsAggregate(e.pattern)
            is Expr.Case -> (e.arg?.let(::containsAggregate) ?: false) || e.whens.any { containsAggregate(it.first) || containsAggregate(it.second) } || (e.default?.let(::containsAggregate) ?: false)
            else -> false
        }
    }

    // ---- FROM ---------------------------------------------------------------------------------------------------------------------------

    /** WHERE conjuncts that mention one table only, by the table's name or alias, to be applied (and used for an index lookup) when that table is read inside a join. */
    private var pushdown: Map<String, List<Expr>> = emptyMap()
    /** While a view's query is planned for CREATE VIEW: collects every relation it reads. */
    internal var dependencies: MutableSet<Relation>? = null
    /** While a view or materialized view is created: records which relation each table name in its query resolved to. */
    internal var bindingRecorder: MutableMap<Pair<String?, String>, Relation>? = null
    /** While the stored query of a view is planned: the relations its table names meant when it was created (consulted before the catalog, so renames do not break it). */
    private var bindingScope: Map<Pair<String?, String>, Relation>? = null

    /** The relation a table name in the query being planned stands for: the one a view was created with when planning a view's stored query, otherwise whatever the catalog says now. */
    private fun relationNamed(n: QName): Relation {
        val bound = bindingScope?.get(n.schema to n.name)
        val rel = bound ?: try {
            s.relationOf(n)
        } catch (e: PgException) {
            // reading from a schema that does not exist is a missing relation
            if (e.sqlState != SqlState.INVALID_SCHEMA_NAME) throw e
            throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist")
        }
        // a foreign table has no handler: that error comes before the privilege check, as on the server
        if (dependencies == null && rel is Table && rel.foreignServer != null) s.foreignTables.noHandler(rel)
        s.enforce.requireRead(rel)
        return rel
    }

    /** Plans the stored [query] of a view or materialized view with the table names it was created with. */
    internal fun planBound(query: S.Select, bindings: Map<Pair<String?, String>, Relation>, a: Analyzer, columnAliases: Map<Relation, Map<String, String>> = emptyMap()): QueryPlan {
        val saved = bindingScope; val savedColumns = bindingColumns; bindingScope = bindings; bindingColumns = columnAliases
        try { return planSelect(query, a, null) } finally { bindingScope = saved; bindingColumns = savedColumns }
    }
    private var bindingColumns: Map<Relation, Map<String, String>> = emptyMap()

    /**
     * Which top-level WHERE conjuncts can be applied to a single base table of the FROM list before joining: those whose columns all belong to that table, and only
     * for tables on the preserved side of every outer join above them (a predicate on the nullable side would change which rows get null-extended). The whole WHERE
     * still runs after the join, so this only makes the scans smaller.
     */
    private fun pushdownFor(from: List<FromItem>, where: Expr?): Map<String, List<Expr>> {
        if (where == null || (from.size == 1 && from[0] is TableRef)) return emptyMap()
        val bases = LinkedHashMap<String, Pair<Relation, Boolean>>()
        var simple = true
        fun collect(item: FromItem, pushable: Boolean) {
            when (item) {
                is TableRef -> bases[item.alias ?: item.name.name] = relationNamed(item.name) to pushable
                is Join -> {
                    val (lp, rp) = when (item.type) { JoinType.INNER, JoinType.CROSS -> pushable to pushable; JoinType.LEFT -> pushable to false; JoinType.RIGHT -> false to pushable; JoinType.FULL -> false to false }
                    collect(item.left, lp); collect(item.right, rp)
                }
                else -> simple = false
            }
        }
        try { from.forEach { collect(it, true) } } catch (e: PgException) { return emptyMap() }
        if (!simple || bases.size < 2) return emptyMap()
        val offsets = ArrayList<Int>(); val cols = ArrayList<ScopeColumn>(); var width = 0
        for ((alias, rp) in bases) { offsets += width; cols += rp.first.columns.mapIndexed { i, c -> ScopeColumn(alias, c.name, c.type, width + i, collation = c.collation) }; width += rp.first.columns.size }
        val scope = Scope(cols)
        val aliases = bases.keys.toList()
        val out = LinkedHashMap<String, MutableList<Expr>>()
        for (c in splitAnd(where)) {
            val refs = try { columnRefs(c, scope) } catch (e: PgException) { null } ?: continue
            val owners = refs.map { col -> offsets.indexOfLast { it <= col } }.toSet()
            if (owners.size != 1) continue
            val alias = aliases[owners.first()]
            val (rel, pushable) = bases.getValue(alias)
            if (pushable && rel is Table) out.getOrPut(alias) { ArrayList() } += c
        }
        return out
    }

    /** A base table read with some WHERE conjuncts applied up front, through an index when they pin one. */
    private fun pushedScan(rel: Table, item: TableRef, locked: Boolean, pushed: List<Expr>, a: Analyzer): FromPlan {
        val tscope = scopeOf(rel, item.alias)
        val bound = pushed.mapNotNull { e -> try { a.boolean(a.bind(e, tscope)) } catch (x: PgException) { null } }        // one that cannot be bound alone is left to the full WHERE
        val probe = IndexProbe.plan(rel, if (pushed.size == 1) pushed[0] else Expr.And(pushed), a, tscope)
        val scope = if (locked) Scope(tscope.columns + ScopeColumn(item.alias ?: rel.name, "\$ver", Text, tscope.columns.size, hidden = true)) else tscope
        return FromPlan(scope, if (locked) null else BaseScan(rel, bound)) { ctx, snap ->
            val base = probe?.invoke(ctx)?.filter { ctx.env.tick(); it.visibleTo(snap) } ?: rel.data.scan().filter { ctx.env.tick(); it.visibleTo(snap) }
            base.filter { v -> bound.all { it.eval(v.values, ctx) == true } }.map { v -> if (locked) cat(v.values, arrayOf<Any?>(v)) else v.values }
        }
    }

    // ---- common table expressions ----------------------------------------------------------------------------------------------------

    /** The rows of the previous round of a recursive WITH, read by its recursive term. */
    internal class WorkTable(val columns: List<ColumnInfo>) { @Volatile var rows: List<Array<Any?>> = emptyList() }

    /** A recursive WITH query: the non-recursive term, the recursive term, and how they are combined. */
    internal class Recursion(val columns: List<ColumnInfo>, val base: QueryPlan, val step: QueryPlan, val work: WorkTable, val all: Boolean) {
        fun run(ctx: EvalContext, snap: Snapshot): List<Array<Any?>> {
            val out = ArrayList<Array<Any?>>(); val seen = if (all) null else HashSet<List<Any?>>()
            fun take(rows: List<Array<Any?>>): List<Array<Any?>> {
                val fresh = if (seen == null) rows else rows.filter { r -> seen.add(r.map { v -> TypeSupport.key(v) }) }
                out += fresh; return fresh
            }
            var working = take(base.run(ctx, snap))
            while (working.isNotEmpty()) {
                ctx.env.tick()
                work.rows = working
                working = take(step.run(ctx, snap))
                if (out.size > 1_000_000) throw PgException("54000", "recursive query produced more than 1,000,000 rows")
            }
            work.rows = emptyList()
            return out
        }
    }

    /** One name a query can read: a plain CTE (planned where it is read, seeing the CTEs that came before it), a recursive one, or the working table inside the recursive term. */
    internal class CteDef(val name: String, val columnNames: List<String>, val query: S.Select?, val visible: Map<String, CteDef>, val work: WorkTable? = null, val recursion: Recursion? = null,
                          /** The enclosing query's scope when this WITH sits in a subquery: the CTE's own query may read those outer columns. */ val outer: Scope? = null)

    private var ctes: Map<String, CteDef> = dml.ctes
    /** The scope of the query enclosing the one being planned (what a LATERAL item or a correlated subquery may reference besides its own FROM list). */
    private var enclosing: Scope? = null

    private fun readsName(q: S.Select, name: String): Boolean {
        fun item(f: FromItem): Boolean = when (f) { is TableRef -> f.name.schema == null && f.name.name == name; is Join -> item(f.left) || item(f.right); is SubSelect -> readsName(f.query, name); else -> false }
        return q.from.any(::item) || (q.setOp?.let { readsName(it.left, name) || readsName(it.right, name) } ?: false)
    }

    private fun registerCtes(st: S.Select, a: Analyzer, outer: Scope?): Map<String, CteDef> = registerFor(st.with, st.withRecursive, a, outer)

    /** The CTE definitions in scope after [with], on top of the ones already visible (those of an enclosing DML statement). */
    /** Data-modifying WITH queries planned so far, each with the work table that holds its RETURNING rows once it has run. */
    private val pending = ArrayList<Pair<WorkTable, Dml.DmlPlan>>()
    internal fun takePending(): List<Pair<WorkTable, Dml.DmlPlan>> = pending.toList().also { pending.clear() }

    internal fun registerFor(with: List<S.Cte>, recursive: Boolean, a: Analyzer, outer: Scope? = null): Map<String, CteDef> {
        var cur = ctes
        with.groupBy { it.name }.filter { it.value.size > 1 }.keys.firstOrNull()?.let { throw PgException("42712", "WITH query name \"$it\" specified more than once") }
        for (c in with) {
            if (c.modifying != null) {
                val saved = dml.ctes; dml.ctes = cur
                val plan = try { dml.planModifying(c.modifying!!, Analyzer(s.session, a.paramTypes)) } finally { dml.ctes = saved }
                val work = WorkTable(plan.columns ?: emptyList()); pending += work to plan
                cur = cur + (c.name to CteDef(c.name, c.columnNames, null, cur, work))
                continue
            }
            cur = cur + (c.name to (if (recursive && readsName(c.query, c.name)) planRecursiveCte(c, cur, a, outer) else CteDef(c.name, c.columnNames, c.query, cur, outer = outer)))
        }
        return cur
    }

    private fun planRecursiveCte(c: S.Cte, visible: Map<String, CteDef>, a: Analyzer, outer: Scope?): CteDef {
        val so = c.query.setOp
        if (so == null || so.op != com.sunbeamforce.lethe.sql.SetOperator.UNION || !readsName(so.right, c.name) || readsName(so.left, c.name))
            throw PgException("42P19", "recursive query \"${c.name}\" does not have the form non-recursive-term UNION [ALL] recursive-term")
        if (c.query.orderBy.isNotEmpty() || c.query.limit != null || c.query.offset != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "ORDER BY, LIMIT or OFFSET on a recursive WITH query is not supported yet")
        val saved = ctes
        try {
            ctes = visible
            val base = planSelect(so.left, Analyzer(s.session, a.paramTypes), outer)
            val cols = base.columns.mapIndexed { i, ci -> ColumnInfo(c.columnNames.getOrNull(i) ?: ci.name, if (ci.type === UnknownType) Text else ci.type) }
            val work = WorkTable(cols)
            ctes = visible + (c.name to CteDef(c.name, c.columnNames, null, visible, work))
            val step = planSelect(so.right, Analyzer(s.session, a.paramTypes), outer)
            if (step.columns.size != cols.size) throw PgException(SqlState.SYNTAX_ERROR, "recursive query \"${c.name}\" has ${step.columns.size} columns but the non-recursive term has ${cols.size}")
            return CteDef(c.name, c.columnNames, null, visible, null, Recursion(cols, base, step, work, so.all), outer)
        } finally { ctes = saved }
    }

    private fun cteScan(def: CteDef, item: TableRef, a: Analyzer): FromPlan {
        val cols: List<ColumnInfo>; val run: (EvalContext, Snapshot) -> List<Array<Any?>>
        when {
            def.work != null -> { cols = def.work.columns; run = { _, _ -> def.work.rows } }
            def.recursion != null -> { cols = def.recursion.columns; run = def.recursion::run }
            else -> {
                val saved = ctes; ctes = def.visible
                val plan = try { planSelect(def.query!!, Analyzer(s.session, a.paramTypes), def.outer) } finally { ctes = saved }
                if (def.columnNames.size > plan.columns.size) throw PgException(SqlState.SYNTAX_ERROR, "WITH query \"${def.name}\" has ${plan.columns.size} columns available but ${def.columnNames.size} columns specified")
                cols = plan.columns
                // a WITH query is evaluated once per statement, however often it is read (and before any data-modifying sibling changes what it reads), as PostgreSQL does
                run = if (def.outer == null) { ctx, snap -> ctx.cteRows.getOrPut(def) { plan.run(ctx, snap) } } else plan.run
            }
        }
        val qualifier = item.alias ?: def.name
        return FromPlan(Scope(cols.mapIndexed { i, c -> ScopeColumn(qualifier, def.columnNames.getOrNull(i) ?: c.name, if (c.type === UnknownType) Text else c.type, i, collation = c.collation) }), null, run)
    }

    /** A partitioned table is read as the union of its leaf partitions, each planned like an ordinary table under the same alias (so the WHERE conjuncts and indexes apply to each). */
    private fun partitionedScan(rel: Table, item: TableRef, a: Analyzer): FromPlan {
        dependencies?.add(rel)
        val alias = item.alias ?: item.name.name
        val leaves = rel.leaves()
        if (leaves.isEmpty()) return FromPlan(scopeOf(rel, alias)) { _, _ -> emptyList() }
        val plans = leaves.map { leaf -> partitionLeaves++; try { planFrom(TableRef(QName(leaf.schema, leaf.name), alias), a) } finally { partitionLeaves-- } }
        return FromPlan(Scope(plans[0].scope.columns.map { ScopeColumn(alias, it.name, it.type, it.index, it.hidden, collation = it.collation) })) { ctx, snap -> plans.flatMap { it.rows(ctx, snap) } }
    }

    /**
     * A table other tables inherit from, read without ONLY: its own rows, then those of every table below it, each laid
     * out as the parent's columns (a child keeps its own column order and may have more columns). The system columns
     * (`tableoid`) of each row are its own table's.
     */
    private fun inheritedScan(parent: Table, item: TableRef, a: Analyzer, locking: Boolean): FromPlan {
        if (locking) {
            throw PgException(
                SqlState.FEATURE_NOT_SUPPORTED,
                "SELECT ... FOR UPDATE on a table with inheritance children is not supported yet",
            )
        }
        val tree = parent.inheritanceTree()
        tree.forEach { dependencies?.add(it) }
        val alias = item.alias ?: item.name.name
        val plans = tree.map { table ->
            planFrom(TableRef(QName(table.schema, table.name), alias, item.sample, only = true), a)
        }
        val scope = plans.first().scope
        val width = parent.columns.size
        val systemColumns = scope.columns.size - width
        // where each column of the parent is in a row of a table of the tree, and where its system columns are
        val positions = tree.map { table ->
            IntArray(width + systemColumns) { i ->
                if (i < width) table.columnIndex(parent.columns[i].name) else table.columns.size + (i - width)
            }
        }
        return FromPlan(scope) { ctx, snapshot ->
            tree.indices.flatMap { k ->
                val rows = plans[k].rows(ctx, snapshot)
                if (k == 0) rows else rows.map { row -> Array(positions[k].size) { i -> row[positions[k][i]] } }
            }
        }
    }

    /** `TABLESAMPLE SYSTEM|BERNOULLI (percent) [REPEATABLE (seed)]`: SYSTEM keeps or drops whole blocks of rows, BERNOULLI each row; a seed makes the choice repeat. */
    private fun sampled(item: TableRef, rel: Relation, a: Analyzer): FromPlan {
        val sample = item.sample!!
        if (sample.method != "system" && sample.method != "bernoulli") throw PgException(SqlState.UNDEFINED_OBJECT, "tablesample method ${sample.method} does not exist")
        val percent = a.coerce(a.bind(sample.percent, Scope.EMPTY), Float8)
        val seed = sample.repeatable?.let { a.coerce(a.bind(it, Scope.EMPTY), Float8) }
        val system = sample.method == "system"
        return FromPlan(scopeOf(rel, item.alias)) { ctx, snap ->
            val pct = percent.eval(emptyArray(), ctx) as Double?
            val rows = rel.rows(s, snap)
            if (pct == null) return@FromPlan emptyList()
            if (pct.isNaN() || pct < 0.0 || pct > 100.0) throw PgException("2202H", "sample percentage must be between 0 and 100")
            val seedValue = seed?.let { (it.eval(emptyArray(), ctx) as Double?)?.let { d -> java.lang.Double.doubleToLongBits(d) } }
            val rnd = if (seedValue != null) java.util.Random(seedValue) else java.util.Random()
            if (system) {
                val block = 256
                val keep = (0 until (rows.size + block - 1) / block).map { rnd.nextDouble() * 100.0 < pct }
                rows.filterIndexed { i, _ -> keep[i / block] }
            } else rows.filter { rnd.nextDouble() * 100.0 < pct }
        }
    }

    internal fun scopeOfColumns(qualifier: String, columns: List<Pair<String, PgType>>): Scope = Scope(columns.mapIndexed { i, c -> ScopeColumn(qualifier, c.first, c.second, i) })

    private fun planFrom(item0: FromItem, a: Analyzer): FromPlan {
        val plan = planFromNamed(item0, a)
        if (bindingColumns.isEmpty() || item0 !is TableRef) return plan
        val names = bindingScope?.get(item0.name.schema to item0.name.name)?.let { bindingColumns[it] } ?: return plan
        return FromPlan(Scope(plan.scope.columns.map { c -> names[c.name]?.let { ScopeColumn(c.qualifier, it, c.type, c.index, c.hidden, collation = c.collation) } ?: c }), plan.base, plan.rows)
    }

    /** A table read under row level security: its rows are filtered by the policies of the role that reads. */
    private var partitionLeaves = 0          // while the leaves of a partitioned table are planned: only the parent's policies count
    private fun withRowSecurity(item: FromItem, plan: FromPlan, a: Analyzer): FromPlan {
        if (partitionLeaves > 0) return plan
        if (item !is TableRef || (item.name.schema == null && ctes.containsKey(item.name.name))) return plan
        val rel = try { relationNamed(item.name) } catch (e: PgException) { return plan } as? Table ?: return plan
        val own = Scope(plan.scope.columns.map { ScopeColumn(rel.name, it.name, it.type, it.index, it.hidden, collation = it.collation) })          // policies may name the table's columns with its own name
        val pred = s.rls.bound(rel, "SELECT", false, a, own) ?: return plan
        return FromPlan(plan.scope, null) { ctx, snap -> plan.rows(ctx, snap).filter { pred.eval(it, ctx) == true } }
    }

    private fun planFromNamed(item0: FromItem, a: Analyzer): FromPlan = planFromNamed0(item0, a).let { withRowSecurity(item0, it, a) }

    private fun planFromNamed0(item0: FromItem, a: Analyzer): FromPlan = when (val item = if (bindingScope != null && item0 is TableRef && item0.alias == null && !(item0.name.schema == null && ctes.containsKey(item0.name.name))) item0.copy(alias = item0.name.name) else item0) {
        is TableRef -> if (item.name.schema == null && ctes.containsKey(item.name.name)) cteScan(ctes.getValue(item.name.name), item, a) else {
            val bindingKey = item.name.schema to item.name.name
            val rel = relationNamed(item.name)
            bindingRecorder?.putIfAbsent(bindingKey, rel)
            if (rel is Table && rel.foreignServer != null) {
                dependencies?.add(rel)          // a view over a foreign table reads it only when it is queried
                return FromPlan(scopeOf(rel, item.alias)) { _, _ -> s.foreignTables.noHandler(rel) }
            }
            if (rel is Table && rel.partitionKey != null) return partitionedScan(rel, item, a)
            if (rel is Table && !item.only && rel.inheritChildren.isNotEmpty()) {
                val locked = lockTargets[item.alias ?: item.name.name] != null
                return inheritedScan(rel, item, a, locked)
            }
            if (rel is Table && !rel.populated) throw PgException("55000", "materialized view \"${rel.name}\" has not been populated").also { it.hint = "Use the REFRESH MATERIALIZED VIEW command." }
            dependencies?.add(rel)
            if (item.sample != null) return sampled(item, rel, a)
            val lock = lockTargets[item.alias ?: item.name.name]
            val pushed = if (rel is Table && !s.usesSystemColumns) pushdown[item.alias ?: item.name.name].orEmpty() else emptyList()
            if (rel is Table && s.usesSystemColumns && lock == null) systemScan(rel, item)
            else if (rel !is Table && s.usesSystemColumns && rel.schema == "pg_catalog") catalogScan(rel, item)
            else if (pushed.isNotEmpty()) pushedScan(rel as Table, item, lock != null, pushed, a)
            else if (lock != null && rel is Table) {
                // locked table: every row carries its version in a hidden trailing column, so the lock stage can lock exactly what was read
                val cols = scopeOf(rel, item.alias).columns
                FromPlan(Scope(cols + ScopeColumn(item.alias ?: rel.name, "\$ver", Text, cols.size, hidden = true))) { ctx, snap -> rel.data.scan().filter { ctx.env.tick(); it.visibleTo(snap) }.map { cat(it.values, arrayOf<Any?>(it)) } }
            } else FromPlan(scopeOf(rel, item.alias), (rel as? Table)?.let { BaseScan(it, emptyList()) }) { ctx, snap -> rel.rows(s, snap) }
        }
        is Join -> planJoin(item, a)
        is FunctionRef -> planFunction(item, a, enclosing)          // a function in the FROM of a subquery may read the columns of the query around it
        is XmlTableRef -> XmlTables.plan(this, item, a, enclosing)
        is JsonTableRef -> JsonTables.plan(item, a, enclosing)
        is SubSelect -> planSubSelect(item, a, enclosing)               // a derived table sees the columns of the queries around its own, but not those of its FROM siblings (LATERAL adds those in the join)
    }

    private fun planSubSelect(item: SubSelect, a: Analyzer, outer: Scope?): FromPlan {
        val plan = planSelect(item.query, Analyzer(s.session, a.paramTypes), outer)
        val names = plan.columns.mapIndexed { i, c -> item.columnAliases.getOrNull(i) ?: c.name }
        return FromPlan(Scope(plan.columns.mapIndexed { i, c -> ScopeColumn(item.alias, names[i], c.type, i, collation = c.collation) })) { ctx, snap -> plan.run(ctx, snap) }
    }

    /** A scan of a catalog relation with `tableoid` (the oid of the catalog relation itself) and the other system columns empty, as psql's queries ask for them. */
    private fun catalogScan(rel: Relation, item: TableRef): FromPlan {
        val cols = scopeOf(rel, item.alias).columns; val w = cols.size; val q = item.alias ?: rel.name
        val sys = listOf("ctid" to com.sunbeamforce.lethe.engine.types.Tid, "tableoid" to com.sunbeamforce.lethe.engine.types.Oid, "xmin" to com.sunbeamforce.lethe.engine.types.Xid, "xmax" to com.sunbeamforce.lethe.engine.types.Xid,
            "cmin" to com.sunbeamforce.lethe.engine.types.Xid, "cmax" to com.sunbeamforce.lethe.engine.types.Xid)
        val scope = Scope(cols + sys.mapIndexed { i, (n, ty) -> ScopeColumn(q, n, ty, w + i, hidden = true, system = true) })
        val oid = Catalogs.catalogRelationOid(rel.name)
        return FromPlan(scope) { ctx, snap -> rel.rows(s, snap).map { r -> cat(r, arrayOf<Any?>(null, oid, null, null, null, null)) } }
    }

    /** A table scan whose rows also carry the system columns, found by name but not part of `*`: `ctid`, `tableoid`, `xmin`, `xmax`, `cmin`, `cmax`. */
    private fun systemScan(rel: Table, item: TableRef): FromPlan {
        val cols = scopeOf(rel, item.alias).columns; val w = cols.size; val q = item.alias ?: rel.name
        val sys = listOf("ctid" to com.sunbeamforce.lethe.engine.types.Tid, "tableoid" to com.sunbeamforce.lethe.engine.types.Oid, "xmin" to com.sunbeamforce.lethe.engine.types.Xid, "xmax" to com.sunbeamforce.lethe.engine.types.Xid, "cmin" to com.sunbeamforce.lethe.engine.types.Xid, "cmax" to com.sunbeamforce.lethe.engine.types.Xid)
        val scope = Scope(cols + sys.mapIndexed { i, (n, ty) -> ScopeColumn(q, n, ty, w + i, hidden = true, system = true) })
        return FromPlan(scope) { ctx, snap ->
            val oid = s.db.oidOf(rel)
            rel.data.scan().filter { ctx.env.tick(); it.visibleTo(snap) }.map { v ->
                cat(v.values, arrayOf<Any?>(com.sunbeamforce.lethe.engine.types.PgTid(maxOf(v.page, 0).toLong(), v.item), oid, if (v.xmin == com.sunbeamforce.lethe.engine.storage.TransactionManager.FROZEN) 2L else v.xmin, v.xmax, 0L, 0L))
            }
        }
    }

    private fun isLateral(i: FromItem) = i is XmlTableRef || i is JsonTableRef || (i is SubSelect && i.lateral) || (i is FunctionRef && (i.lateral || i.call.args.any { it.toString().contains("ColumnRef(") }))

    /** A table function in FROM, with the column list checked and `WITH ORDINALITY` / `ROWS FROM (...)` applied around the plain call. */
    private fun planFunction(f: FunctionRef, a: Analyzer, outer: Scope? = null): FromPlan {
        val base: FromPlan = if (f.rowsFrom.isEmpty()) planFunction0(f, a, outer) else {
            val parts = f.rowsFrom.map { c -> planFunction0(FunctionRef(c, null, emptyList(), f.lateral), a, outer) }
            val q = f.alias ?: f.rowsFrom.first().name.name
            val names = parts.flatMap { p -> p.scope.columns.map { it.name } }
            val cols = parts.flatMap { p -> p.scope.columns }.mapIndexed { i, c -> ScopeColumn(q, f.columnAliases.getOrNull(i) ?: names[i], c.type, i, collation = c.collation) }
            val widths = parts.map { it.scope.columns.size }
            FromPlan(Scope(cols)) { ctx, snap ->
                val results = parts.map { it.rows(ctx, snap) }
                val n = results.maxOfOrNull { it.size } ?: 0
                (0 until n).map { r -> val out = arrayOfNulls<Any?>(cols.size); var at = 0; for ((k, res) in results.withIndex()) { res.getOrNull(r)?.let { row -> System.arraycopy(row, 0, out, at, widths[k]) }; at += widths[k] }; out }
            }
        }
        val avail = base.scope.columns.size + (if (f.ordinality) 1 else 0)
        if (f.columnAliases.size > avail) throw PgException("42P10", "table \"${f.alias ?: f.call.name.name}\" has $avail columns available but ${f.columnAliases.size} columns specified")
        if (!f.ordinality) return base
        val q = base.scope.columns.firstOrNull()?.qualifier ?: (f.alias ?: f.call.name.name)
        val n = base.scope.columns.size
        return FromPlan(Scope(base.scope.columns + ScopeColumn(q, f.columnAliases.getOrNull(n) ?: "ordinality", Int8, n))) { ctx, snap -> base.rows(ctx, snap).mapIndexed { i, r -> r + (i + 1L) } }
    }

    private fun planFunction0(f0: FunctionRef, a: Analyzer, outer: Scope? = null): FromPlan {
        val f = if (f0.call.name.name in SrfRewrites.names) f0.copy(call = SrfRewrites.rewrite(f0.call), alias = f0.alias ?: f0.call.name.name, columnAliases = if (f0.call.name.name == "each" && f0.columnAliases.isEmpty()) listOf("key", "value") else f0.columnAliases) else f0
        val name = f.call.name.name
        val argScope = if (outer == null) Scope.EMPTY else Scope.EMPTY.withParent(outer)
        RecordFunctions.plan(s, f, a, argScope)?.let { return it }
        Tablefunc.plan(s, f, a, argScope)?.let { return it }
        if (f.columnDefs.isNotEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "a column definition list is only allowed for functions returning \"record\"")
        s.db.functionsNamed(f.call.name.schema ?: "public", name).takeIf { it.isNotEmpty() }?.let { cands ->
            val (fn, bound) = UserFunctions.resolve(a, cands, f.call.args.map { a.bind(it, argScope) }, f.call.variadic) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name does not exist")
            val composite = fn.returnKind == ReturnKind.SCALAR && fn.returnType is RecordType
            val compositeSet = fn.returnKind == ReturnKind.SET_SCALAR && fn.returnType is RecordType
            val cols: List<Pair<String, PgType>> = when (fn.returnKind) {
                ReturnKind.SET_ROWS -> fn.columns
                ReturnKind.SCALAR -> if (composite) (fn.returnType as RecordType).fields else listOf((f.columnAliases.firstOrNull() ?: fn.params.singleOrNull { it.mode == "OUT" || it.mode == "INOUT" }?.name ?: f.alias ?: fn.name) to fn.returnType!!)
                ReturnKind.SET_SCALAR -> if (compositeSet) (fn.returnType as RecordType).fields else listOf((f.columnAliases.firstOrNull() ?: f.alias ?: fn.name) to fn.returnType!!)
                else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "function ${fn.name} returns no rows")
            }
            val qualifier = f.alias ?: fn.name
            return FromPlan(Scope(cols.mapIndexed { i, c -> ScopeColumn(qualifier, f.columnAliases.getOrNull(i) ?: c.first, c.second, i) })) { ctx, _ ->
                val vals = bound.map { it.eval(emptyArray(), ctx) }
                if (composite) listOf((ctx.env.callFunction(fn, vals) as List<*>?)?.toTypedArray() ?: arrayOfNulls<Any?>(cols.size))
                else if (fn.returnKind == ReturnKind.SCALAR) listOf(arrayOf(ctx.env.callFunction(fn, vals))) else ctx.env.callSetFunction(fn, vals)
            }
        }
        if (name == "unnest" && f.call.args.size > 1) {
            val ins = f.call.args.map { a.bind(it, argScope) }
            val types = ins.map { (it.type as? ArrayType ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function unnest(${ins.joinToString(", ") { x -> TypeSupport.display(x.type) }}) does not exist")).element }
            val q = f.alias ?: name
            return FromPlan(Scope(types.mapIndexed { i, t -> ScopeColumn(q, f.columnAliases.getOrNull(i) ?: name, t, i) })) { ctx, _ ->
                val lists = ins.map { (it.eval(emptyArray(), ctx) as List<*>?) ?: emptyList<Any?>() }
                val n = lists.maxOf { it.size }
                (0 until n).map { r -> Array<Any?>(lists.size) { c -> lists[c].getOrNull(r) } }
            }
        }
        if (name == "_pg_expandarray" && f.call.args.size == 1 && (f.call.name.schema == null || f.call.name.schema == "information_schema")) {
            // information_schema._pg_expandarray(anyarray): one row per element, with its position (what the JDBC driver's index metadata reads)
            val arg = a.bind(f.call.args[0], argScope)
            val at = arg.type as? ArrayType ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function _pg_expandarray(${TypeSupport.display(arg.type)}) does not exist")
            val q = f.alias ?: name
            return FromPlan(Scope(listOf(ScopeColumn(q, f.columnAliases.getOrNull(0) ?: "x", at.element, 0), ScopeColumn(q, f.columnAliases.getOrNull(1) ?: "n", Int4, 1)))) { ctx, _ ->
                ((arg.eval(emptyArray(), ctx) as List<*>?) ?: emptyList<Any?>()).mapIndexed { i, v -> arrayOf(v, i + 1) }
            }
        }
        if (name == "unnest" && f.call.args.size == 1 && a.bind(f.call.args[0], argScope).type is MultiRangeType) {
            val arg = a.bind(f.call.args[0], argScope); val mt = arg.type as MultiRangeType
            return FromPlan(Scope(listOf(ScopeColumn(f.alias ?: name, f.columnAliases.firstOrNull() ?: name, mt.range, 0)))) { ctx, _ -> ((arg.eval(emptyArray(), ctx) as PgMultiRange?)?.ranges ?: emptyList()).map { arrayOf<Any?>(it) } }
        }
        if (name == "unnest" && f.call.args.size == 1) {
            val arg = a.bind(f.call.args[0], argScope)
            val at = arg.type as? ArrayType ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function unnest(${TypeSupport.display(arg.type)}) does not exist")
            val el = at.element
            if (el is RecordType && el.typeName != null) {
                val q = f.alias ?: name
                return FromPlan(Scope(el.fields.mapIndexed { i, fl -> ScopeColumn(q, f.columnAliases.getOrNull(i) ?: fl.first, fl.second, i) })) { ctx, _ ->
                    ((arg.eval(emptyArray(), ctx) as List<*>?) ?: emptyList<Any?>()).map { v -> (v as List<*>?)?.toTypedArray() ?: arrayOfNulls<Any?>(el.fields.size) }
                }
            }
            val col = f.columnAliases.firstOrNull() ?: f.alias ?: name
            return FromPlan(Scope(listOf(ScopeColumn(f.alias ?: name, col, at.element, 0)))) { ctx, _ -> ((arg.eval(emptyArray(), ctx) as List<*>?) ?: emptyList<Any?>()).map { arrayOf(it) } }
        }
        if (name == "jsonb_path_query" || name == "jsonb_path_query_tz") {
            val arr = JsonOps.pathQueryArray(a, name, f.call.args.map { a.bind(it, argScope) })
            val q = f.alias ?: name
            return FromPlan(Scope(listOf(ScopeColumn(q, f.columnAliases.firstOrNull() ?: f.alias ?: name, Jsonb, 0)))) { ctx, _ -> arr.eval(emptyArray(), ctx)?.let { v -> (JsonOps.parse(v) as Json.Arr).elements.map { arrayOf<Any?>(JsonbValue(Jsonb.normalize(it))) } } ?: emptyList() }
        }
        if (name in JsonOps.srfNames || name in JsonOps.eachNames) {
            if (f.call.args.size != 1) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name does not exist")
            val arg0 = a.bind(f.call.args[0], argScope)
            val arg = if (arg0.type === UnknownType) a.coerce(arg0, Jsonb) else arg0
            if (arg.type !== Jsonb && arg.type !== JsonType) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${TypeSupport.display(arg.type)}) does not exist")
            val q = f.alias ?: name
            if (name in JsonOps.eachNames) {
                val names = listOf(f.columnAliases.getOrNull(0) ?: "key", f.columnAliases.getOrNull(1) ?: "value")
                return FromPlan(Scope(listOf(ScopeColumn(q, names[0], Text, 0), ScopeColumn(q, names[1], JsonOps.eachValueType(name), 1)))) { ctx, _ -> arg.eval(emptyArray(), ctx)?.let { JsonOps.each(name, JsonOps.parse(it)) } ?: emptyList() }
            }
            val fn = JsonOps.setFunction(name)!!
            return FromPlan(Scope(listOf(ScopeColumn(q, f.columnAliases.firstOrNull() ?: f.alias ?: (if (name.endsWith("_keys")) name else "value"), JsonOps.setFunctionType(name), 0)))) { ctx, _ -> arg.eval(emptyArray(), ctx)?.let { fn(JsonOps.parse(it)).map { v -> arrayOf(v) } } ?: emptyList() }
        }
        if (name == "regexp_matches" || name == "regexp_split_to_table") {
            val raw = f.call.args.map { a.bind(it, argScope) }
            if (raw.size !in 2..3 || raw.any { it.type !== UnknownType && !TypeSupport.isTextLike(it.type) }) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${raw.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
            val targs = raw.map { a.coerce(it, Text) }
            val matches = name == "regexp_matches"
            return FromPlan(Scope(listOf(ScopeColumn(f.alias ?: name, f.columnAliases.firstOrNull() ?: name, if (matches) ArrayType(Text) else Text, 0)))) { ctx, _ ->
                val v = targs.map { it.eval(emptyArray(), ctx) as String? }
                if (v.any { it == null }) emptyList() else (if (matches) Library.regexpMatches(v[0]!!, v[1]!!, v.getOrNull(2) ?: "") else Library.regexpSplit(v[0]!!, v[1]!!, v.getOrNull(2) ?: "")).map { arrayOf<Any?>(it) }
            }
        }
        if (name == "aclexplode") {
            if (f.call.args.size != 1) throw PgException(SqlState.UNDEFINED_FUNCTION, "function aclexplode does not exist")
            val arg0 = a.bind(f.call.args[0], argScope); val arg = if (arg0.type === UnknownType) a.coerce(arg0, ArrayType(AclItem)) else arg0
            val q = f.alias ?: name
            val names = listOf("grantor", "grantee", "privilege_type", "is_grantable").mapIndexed { i, n -> f.columnAliases.getOrNull(i) ?: n }
            return FromPlan(Scope(listOf(ScopeColumn(q, names[0], Oid, 0), ScopeColumn(q, names[1], Oid, 1), ScopeColumn(q, names[2], Text, 2), ScopeColumn(q, names[3], Bool, 3)))) { ctx, _ -> s.grants.explode(arg.eval(emptyArray(), ctx) as List<*>?).map { it.toTypedArray() } }
        }
        if (name == "pg_available_extensions" && f.call.args.isEmpty()) {
            val q = f.alias ?: name; val names = listOf("name", "default_version", "comment").mapIndexed { i, n -> f.columnAliases.getOrNull(i) ?: n }
            return FromPlan(Scope(listOf(ScopeColumn(q, names[0], Name, 0), ScopeColumn(q, names[1], Text, 1), ScopeColumn(q, names[2], Text, 2)))) { _, _ ->
                Extras.available.entries.sortedBy { it.key }.map { (n, v) -> arrayOf<Any?>(n, v.first, v.second) }
            }
        }
        if (name == "pg_options_to_table") {
            val options = a.coerce(a.bind(f.call.args.single(), argScope), ArrayType(Text))
            val qualifier = f.alias ?: name
            val names = listOf("option_name", "option_value").mapIndexed { i, n -> f.columnAliases.getOrNull(i) ?: n }
            val scope = Scope(listOf(ScopeColumn(qualifier, names[0], Text, 0), ScopeColumn(qualifier, names[1], Text, 1)))
            return FromPlan(scope) { ctx, _ ->
                val entries = options.eval(emptyArray(), ctx) as List<*>?
                entries.orEmpty().map { entry -> entry.toString().let { arrayOf<Any?>(it.substringBefore('='), it.substringAfter('=', "")) } }
            }
        }
        if (name == "pg_partition_ancestors") {
            val arg = a.coerce(a.bind(f.call.args.single(), argScope), Oid); val col = f.columnAliases.firstOrNull() ?: "relid"
            return FromPlan(Scope(listOf(ScopeColumn(f.alias ?: name, col, Oid, 0)))) { ctx, _ -> s.partitionAncestors(arg.eval(emptyArray(), ctx) as Long?).map { arrayOf<Any?>(it) } }
        }
        if (name == "pg_listening_channels") {
            val col = f.columnAliases.firstOrNull() ?: f.alias ?: name
            return FromPlan(Scope(listOf(ScopeColumn(f.alias ?: name, col, Text, 0)))) { _, _ -> s.listeningChannels().map { arrayOf<Any?>(it) } }
        }
        if (name != "generate_series") throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name does not exist")
        val args = f.call.args.map { a.bind(it, argScope) }
        if (args.size !in 2..3) throw PgException(SqlState.UNDEFINED_FUNCTION, "function generate_series(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        val col = f.columnAliases.firstOrNull() ?: f.alias ?: "generate_series"
        val series = TableFunctions.generateSeries(a, args)
        return FromPlan(Scope(listOf(ScopeColumn(f.alias ?: "generate_series", col, series.first, 0)))) { ctx, _ -> series.second(emptyArray(), ctx).map { arrayOf(it) } }
    }

    private fun planJoin(j: Join, a: Analyzer): FromPlan {
        var rightLateral = isLateral(j.right)
        val l = planFrom(j.left, a)
        val leftScope = l.scope.withParent(enclosing)
        var rPlan: FromPlan? = null
        if (rightLateral && (j.type == JoinType.RIGHT || j.type == JoinType.FULL)) {
            // allowed only when the item does not actually read the left side
            rPlan = try { planFrom(j.right, a) } catch (e: PgException) { throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "invalid reference to FROM-clause entry for a LATERAL item").also { it.hint = "The combining JOIN type must be INNER or LEFT for a LATERAL reference." } }
            rightLateral = false
        }
        val r = rPlan ?: if (!rightLateral) planFrom(j.right, a) else when (val rt = j.right) { is SubSelect -> planSubSelect(rt, a, leftScope); is FunctionRef -> planFunction(rt, a, leftScope); is XmlTableRef -> XmlTables.plan(this, rt, a, leftScope); is JsonTableRef -> JsonTables.plan(rt, a, leftScope); else -> planFrom(rt, a) }
        val lw = l.scope.columns.size; val rw = r.scope.columns.size
        var cols = l.scope.columns + r.scope.columns.map { ScopeColumn(it.qualifier, it.name, it.type, it.index + lw, it.hidden, collation = it.collation) }
        var on: Bound? = null
        if (j.using.isNotEmpty()) {
            if (j.type == JoinType.FULL) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "FULL JOIN ... USING is not supported yet")
            val conds = j.using.map { n ->
                val lc = l.scope.columns.filter { it.name == n && !it.hidden }.also { if (it.size != 1) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" specified in USING clause does not exist in left table") }[0]
                val rc = r.scope.columns.filter { it.name == n && !it.hidden }.also { if (it.size != 1) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" specified in USING clause does not exist in right table") }[0]
                val hideRight = j.type != JoinType.RIGHT
                cols = cols.map { c -> if ((hideRight && c.index == rc.index + lw) || (!hideRight && c.index == lc.index)) ScopeColumn(c.qualifier, c.name, c.type, c.index, hidden = true, collation = c.collation) else c }
                Expr.Binary("=", Expr.ColumnRef(lc.qualifier, lc.name), Expr.ColumnRef(rc.qualifier, rc.name))
            }
            val tmp = Scope(cols.map { ScopeColumn(it.qualifier, it.name, it.type, it.index, hidden = false, collation = it.collation) })
            on = a.boolean(a.bind(if (conds.size == 1) conds[0] else Expr.And(conds), tmp))
        }
        val scope = Scope(cols)
        val onScope = Scope(cols.map { ScopeColumn(it.qualifier, it.name, it.type, it.index, collation = it.collation) })
        if (j.on != null) on = a.boolean(a.bind(j.on!!, onScope))
        val cond = on
        val type = j.type
        if (rightLateral) return FromPlan(scope) { ctx, snap ->
            val left = l.rows(ctx, snap); val out = ArrayList<Array<Any?>>()
            for (lr in left) {
                ctx.env.tick()
                var matched = false
                for (rr in r.rows(ctx.withOuter(lr), snap)) {
                    val merged = arrayOfNulls<Any?>(lw + rw); System.arraycopy(lr, 0, merged, 0, lw); System.arraycopy(rr, 0, merged, lw, rw)
                    if (cond == null || cond.eval(merged, ctx) == true) { out += merged; matched = true }
                }
                if (!matched && type == JoinType.LEFT) out += Array(lw + rw) { if (it < lw) lr[it] else null }
            }
            out
        }
        // equalities between a left column expression and a right one become hash keys; whatever else the condition says is checked on each candidate pair
        val keysL = ArrayList<Bound>(); val keysR = ArrayList<Bound>(); val residual = ArrayList<Bound>()
        run {
            val conjuncts: List<Expr> = when { j.on != null -> splitAnd(j.on!!); j.using.isNotEmpty() -> j.using.map { n ->
                val lc = l.scope.columns.first { it.name == n && !it.hidden }; val rc = r.scope.columns.first { it.name == n && !it.hidden }
                Expr.Binary("=", Expr.ColumnRef(lc.qualifier, lc.name), Expr.ColumnRef(rc.qualifier, rc.name)) }; else -> emptyList() }
            val tmpScope = if (j.using.isNotEmpty()) Scope(cols.map { ScopeColumn(it.qualifier, it.name, it.type, it.index, hidden = false, collation = it.collation) }) else onScope
            for (c in conjuncts) {
                var done = false
                if (c is Expr.Binary && c.op == "=") {
                    val li = columnRefs(c.left, tmpScope); val ri = columnRefs(c.right, tmpScope)
                    if (li != null && ri != null && li.isNotEmpty() && ri.isNotEmpty()) {
                        val (le, re) = when { li.all { it < lw } && ri.all { it >= lw } -> c.left to c.right; ri.all { it < lw } && li.all { it >= lw } -> c.right to c.left; else -> null to null }
                        if (le != null && re != null) {
                            val bl = a.bind(le, tmpScope); val br = a.bind(re, tmpScope)
                            if (hashFamily(bl.type) == hashFamily(br.type)) { keysL += bl; keysR += br; done = true }
                        }
                    }
                }
                if (!done) residual += a.boolean(a.bind(c, tmpScope))
            }
        }
        // when the right side is an indexed base table, a small left side can fetch its partners through the index instead of reading the whole right table
        val rbase = r.base
        val rightCols = keysR.map { (it as? BColumn)?.index?.minus(lw) }
        val ix = if (rbase != null && (type == JoinType.INNER || type == JoinType.LEFT) && rightCols.all { it != null }) IndexProbe.indexFor(rbase.table, rightCols.filterNotNull().toSet()) else null
        val ixPositions = ix?.first?.map { c -> rightCols.indexOf(c) }
        if (keysL.isNotEmpty()) return FromPlan(scope) { ctx, snap ->
            val left = l.rows(ctx, snap)
            if (ix != null && rbase != null && ixPositions != null && left.size.toLong() * 16 < rbase.table.data.versionCount) {
                val out = ArrayList<Array<Any?>>()
                val buf = arrayOfNulls<Any?>(lw + rw)
                for (lr in left) {
                    ctx.env.tick()
                    var matched = false
                    java.util.Arrays.fill(buf, null); System.arraycopy(lr, 0, buf, 0, lw)
                    val kvals = keysL.map { it.eval(buf, ctx) }
                    if (ixPositions.none { kvals[it] == null }) {
                        for (v in ix.second(ixPositions.map { TypeSupport.key(kvals[it]) })) {
                            if (!v.visibleTo(snap) || !rbase.filters.all { it.eval(v.values, ctx) == true }) continue
                            System.arraycopy(v.values, 0, buf, lw, rw)
                            if (keysR.indices.all { i -> kvals[i] != null && TypeSupport.key(kvals[i]) == TypeSupport.key(keysR[i].eval(buf, ctx)) } && residual.all { it.eval(buf, ctx) == true }) { out += buf.copyOf(); matched = true }
                        }
                    }
                    if (!matched && type == JoinType.LEFT) out += Array(lw + rw) { if (it < lw) lr[it] else null }
                }
                return@FromPlan out
            }
            val right = r.rows(ctx, snap)
            val out = ArrayList<Array<Any?>>()
            val rightMatched = BooleanArray(right.size)
            val buf = arrayOfNulls<Any?>(lw + rw)
            val table = HashMap<List<Any?>, MutableList<Int>>()
            for ((ri, rr) in right.withIndex()) {
                ctx.env.tick()
                java.util.Arrays.fill(buf, null); System.arraycopy(rr, 0, buf, lw, rw)
                val k = keysR.map { it.eval(buf, ctx) }
                if (k.none { it == null }) table.getOrPut(k.map { TypeSupport.key(it) }) { ArrayList() } += ri
            }
            for (lr in left) {
                ctx.env.tick()
                var matched = false
                java.util.Arrays.fill(buf, null); System.arraycopy(lr, 0, buf, 0, lw)
                val k = keysL.map { it.eval(buf, ctx) }
                val candidates = if (k.any { it == null }) null else table[k.map { TypeSupport.key(it) }]
                if (candidates != null) for (ri in candidates) {
                    System.arraycopy(right[ri], 0, buf, lw, rw)
                    if (residual.all { it.eval(buf, ctx) == true }) { out += buf.copyOf(); matched = true; rightMatched[ri] = true }
                }
                if (!matched && (type == JoinType.LEFT || type == JoinType.FULL)) out += Array(lw + rw) { if (it < lw) lr[it] else null }
            }
            if (type == JoinType.RIGHT || type == JoinType.FULL) for ((ri, rr) in right.withIndex()) if (!rightMatched[ri]) out += Array(lw + rw) { if (it < lw) null else rr[it - lw] }
            out
        }
        return FromPlan(scope) { ctx, snap ->
            val left = l.rows(ctx, snap); val right = r.rows(ctx, snap)
            val out = ArrayList<Array<Any?>>()
            val rightMatched = BooleanArray(right.size)
            val buf = arrayOfNulls<Any?>(lw + rw)
            for (lr in left) {
                var matched = false
                System.arraycopy(lr, 0, buf, 0, lw)
                for ((ri, rr) in right.withIndex()) {
                    ctx.env.tick()
                    System.arraycopy(rr, 0, buf, lw, rw)
                    if (cond == null || cond.eval(buf, ctx) == true) { out += buf.copyOf(); matched = true; rightMatched[ri] = true }
                }
                if (!matched && (type == JoinType.LEFT || type == JoinType.FULL)) out += Array(lw + rw) { if (it < lw) lr[it] else null }
            }
            if (type == JoinType.RIGHT || type == JoinType.FULL) for ((ri, rr) in right.withIndex()) if (!rightMatched[ri]) out += Array(lw + rw) { if (it < lw) null else rr[it - lw] }
            out
        }
    }

    /** Which values compare equal by their hash key: all integers together, all text types together, numerics together; anything else only with its own type. */
    private fun hashFamily(t: PgType): Any = when {
        TypeSupport.isInteger(t) -> "int"
        t === Text || t is VarcharType -> "text"
        t is NumericType -> "num"
        else -> t::class
    }

    // ---- join planning: conjunct pushdown and hash joins -----------------------------------------------------------------------------------

    private fun splitAnd(e: Expr): List<Expr> = if (e is Expr.And) e.args.flatMap(::splitAnd) else listOf(e)

    /** Column indexes (of [scope], this query level) an expression reads; null when it contains a subquery or something not analysed (treated as "all"). */
    internal fun columnRefs(e: Expr, scope: Scope): Set<Int>? {
        val out = HashSet<Int>()
        fun walk(x: Expr): Boolean = when (x) {
            is Expr.ColumnRef -> { val (lvl, c) = scope.resolveOuter(x.qualifier, x.name); if (lvl == 0) out += c.index; true }
            is Expr.Const, is Expr.Param, Expr.Default -> true
            is Expr.Binary -> walk(x.left) && walk(x.right); is Expr.Unary -> walk(x.arg); is Expr.Not -> walk(x.arg); is Expr.IsNull -> walk(x.arg); is Expr.Cast -> walk(x.arg)
            is Expr.And -> x.args.all(::walk); is Expr.Or -> x.args.all(::walk); is Expr.Coalesce -> x.args.all(::walk)
            is Expr.In -> walk(x.arg) && x.values.all(::walk); is Expr.Like -> walk(x.arg) && walk(x.pattern); is Expr.Subscript -> walk(x.arg) && x.subs.all { s -> (s.lower?.let(::walk) ?: true) && (s.upper?.let(::walk) ?: true) }; is Expr.FieldSelect -> walk(x.arg)
            is Expr.Call -> x.over == null && x.args.all(::walk); is Expr.Distinct -> walk(x.left) && walk(x.right); is Expr.AnyAll -> walk(x.left) && walk(x.array)
            is Expr.Case -> (x.arg?.let(::walk) ?: true) && x.whens.all { walk(it.first) && walk(it.second) } && (x.default?.let(::walk) ?: true)
            else -> false
        }
        return if (walk(e)) out else null
    }

    private class Conjunct(val expr: Expr, val bound: Bound, val items: Set<Int>?, val left: Bound?, val leftItems: Set<Int>?, val right: Bound?, val rightItems: Set<Int>?)

    /**
     * Comma-separated FROM items with a WHERE clause: single-item conjuncts are applied as each item is read, items are joined greedily
     * (smallest first, preferring ones linked by an equality) with hash joins on those equalities, and every other conjunct runs as soon as
     * all the items it names have been joined. Rows keep the original full-width layout so bound expressions stay valid.
     */
    private fun planFromWhere(items: List<FromItem>, where: Expr?, a: Analyzer, outer: Scope?): Pair<FromPlan, Bound?> {
        val plans = items.map { planFrom(it, a) }
        val offsets = ArrayList<Int>(); var width = 0
        val cols = ArrayList<ScopeColumn>()
        for (p in plans) { offsets += width; cols += p.scope.columns.map { ScopeColumn(it.qualifier, it.name, it.type, it.index + width, it.hidden) }; width += p.scope.columns.size }
        val scope = Scope(cols).withParent(outer)
        fun itemOf(col: Int) = offsets.indexOfLast { it <= col }
        fun itemsOf(refs: Set<Int>?): Set<Int>? = refs?.map(::itemOf)?.toSet()
        val conjuncts = (where?.let(::splitAnd) ?: emptyList()).map { c ->
            val items0 = itemsOf(columnRefs(c, scope))
            var l: Bound? = null; var r: Bound? = null; var li: Set<Int>? = null; var ri: Set<Int>? = null
            if (c is Expr.Binary && c.op == "=" && items0 != null) {
                li = itemsOf(columnRefs(c.left, scope)); ri = itemsOf(columnRefs(c.right, scope))
                if (li != null && ri != null && li.isNotEmpty() && ri.isNotEmpty()) { l = a.bind(c.left, scope); r = a.bind(c.right, scope) }
            }
            Conjunct(c, a.boolean(a.bind(c, scope)), items0, l, li, r, ri)
        }
        val run: (EvalContext, Snapshot) -> List<Array<Any?>> = { ctx, snap ->
            fun place(i: Int, r: Array<Any?>): Array<Any?> { val f = arrayOfNulls<Any?>(width); System.arraycopy(r, 0, f, offsets[i], r.size); return f }
            val remaining = conjuncts.toMutableList()
            val loaded = plans.mapIndexed { i, p ->
                var rows = p.rows(ctx, snap).map { place(i, it) }
                val mine = remaining.filter { it.items != null && it.items.size == 1 && it.items.first() == i }
                if (mine.isNotEmpty()) { remaining.removeAll(mine); rows = rows.filter { r -> mine.all { it.bound.eval(r, ctx) == true } } }
                rows
            }
            val joined = HashSet<Int>()
            val start = plans.indices.minByOrNull { loaded[it].size }!!
            joined += start
            var current: List<Array<Any?>> = loaded[start]
            fun applyReady() {
                val ready = remaining.filter { it.items != null && joined.containsAll(it.items) }
                if (ready.isNotEmpty()) { remaining.removeAll(ready); current = current.filter { r -> ready.all { it.bound.eval(r, ctx) == true } } }
            }
            applyReady()
            while (joined.size < plans.size) {
                val candidates = plans.indices.filter { it !in joined }
                // an item linked to the joined set by an equality conjunct, if any (smallest first)
                val link = candidates.mapNotNull { j -> remaining.firstOrNull { c -> c.left != null && ((c.leftItems!!.all { it in joined } && c.rightItems == setOf(j)) || (c.rightItems!!.all { it in joined } && c.leftItems == setOf(j))) }?.let { j to it } }.minByOrNull { loaded[it.first].size }
                val next: List<Array<Any?>>
                val j: Int
                if (link != null) {
                    j = link.first; val c = link.second; remaining.remove(c)
                    val (probeExpr, buildExpr) = if (c.leftItems!!.all { it in joined } && c.rightItems == setOf(j)) c.left!! to c.right!! else c.right!! to c.left!!
                    val table = HashMap<List<Any?>, MutableList<Array<Any?>>>()
                    for (r in loaded[j]) { val k = buildExpr.eval(r, ctx); if (k != null) table.getOrPut(listOf(TypeSupport.key(k))) { ArrayList() } += r }
                    val out = ArrayList<Array<Any?>>()
                    for (cr in current) {
                        val k = probeExpr.eval(cr, ctx) ?: continue
                        val matches = table[listOf(TypeSupport.key(k))] ?: continue
                        for (m in matches) { ctx.env.tick(); val merged = cr.copyOf(); System.arraycopy(m, offsets[j], merged, offsets[j], plans[j].scope.columns.size); out += merged }
                    }
                    next = out
                } else {
                    j = candidates.minByOrNull { loaded[it].size }!!
                    val out = ArrayList<Array<Any?>>()
                    for (cr in current) for (m in loaded[j]) { ctx.env.tick(); val merged = cr.copyOf(); System.arraycopy(m, offsets[j], merged, offsets[j], plans[j].scope.columns.size); out += merged }
                    next = out
                }
                joined += j; current = next
                applyReady()
            }
            // whatever is left (conjuncts naming no item, or analysed as "all")
            if (remaining.isNotEmpty()) current = current.filter { r -> remaining.all { it.bound.eval(r, ctx) == true } }
            current
        }
        return FromPlan(scope, null, run) to null
    }

    internal fun planFromList(items: List<FromItem>, a: Analyzer): FromPlan? = when {
        items.isEmpty() -> null
        else -> items.map { planFrom(it, a) }.reduce { x, y ->
            val lw = x.scope.columns.size; val rw = y.scope.columns.size
            FromPlan(Scope(x.scope.columns + y.scope.columns.map { ScopeColumn(it.qualifier, it.name, it.type, it.index + lw, it.hidden) })) { ctx, snap ->
                val l = x.rows(ctx, snap); val r = y.rows(ctx, snap)
                l.flatMap { a1 -> r.map { b1 -> Array(lw + rw) { if (it < lw) a1[it] else b1[it - lw] } } }
            }
        }
    }

    // ---- SELECT -------------------------------------------------------------------------------------------------------------------------

    /** A set-returning call in the select list (`select generate_series(1, 5)`) becomes a cross-joined table function, which is what it means for a single such call. */
    private fun rewriteSetReturning(st: S.Select): S.Select {
        val extra = ArrayList<FromItem>()
        fun isSrf(e: Expr) = e is Expr.Call && e.name.name == "generate_series" && e.args.none { containsColumn(it) }
        fun rw(e: Expr): Expr = when {
            isSrf(e) -> { val alias = "__srf${extra.size}"; extra += FunctionRef(e as Expr.Call, alias, listOf("generate_series")); Expr.ColumnRef(alias, "generate_series") }
            e is Expr.Binary -> Expr.Binary(e.op, rw(e.left), rw(e.right))
            e is Expr.Cast -> Expr.Cast(rw(e.arg), e.type)
            e is Expr.Call -> Expr.Call(e.name, e.args.map(::rw), e.star, e.distinct)
            else -> e
        }
        val items = st.items.map { if (it is SelectItem.Item) SelectItem.Item(rw(it.expr), it.alias ?: if (isSrf(it.expr)) "generate_series" else null) else it }
        return if (extra.isEmpty()) st else st.copy(items = items, from = st.from + extra)
    }

    private fun containsColumn(e: Expr): Boolean = when (e) {
        is Expr.ColumnRef -> true; is Expr.Binary -> containsColumn(e.left) || containsColumn(e.right); is Expr.Unary -> containsColumn(e.arg); is Expr.Cast -> containsColumn(e.arg)
        is Expr.Call -> e.args.any(::containsColumn); is Expr.SubQuery -> true; else -> false
    }

    private fun planSetOp(st: S.Select, a: Analyzer, outer: Scope?): QueryPlan {
        val so = st.setOp!!
        val l = planSelect(so.left, a, outer); val r = planSelect(so.right, a, outer)
        if (l.columns.size != r.columns.size) throw PgException(SqlState.SYNTAX_ERROR, "each ${so.op.name} query must have the same number of columns")
        val types = l.columns.indices.map { i ->
            val lc = l.columns[i]; val rc = r.columns[i]
            if (lc.untyped && !rc.untyped) return@map rc.type
            if (rc.untyped && !lc.untyped) return@map lc.type
            val c = TypeSupport.commonType(lc.type, rc.type) ?: throw PgException(SqlState.DATATYPE_MISMATCH, "${so.op.name} types ${TypeSupport.display(l.columns[i].type)} and ${TypeSupport.display(r.columns[i].type)} cannot be matched")
            if (c === UnknownType) Text else c
        }
        val columns = l.columns.mapIndexed { i, c -> ColumnInfo(c.name, types[i]) }
        fun conv(rows: List<Array<Any?>>, from: List<ColumnInfo>, ctx: EvalContext) = rows.map { row -> Array(row.size) { i -> row[i]?.let { v -> if (from[i].untyped && from[i].type !== types[i]) types[i].parse(v as String, ctx.env.session) else BCast.convert(v, from[i].type, types[i], false, ctx.env.session) } } }
        // ORDER BY applies to the combined output: by position or output name
        val order = st.orderBy.map { ob ->
            val e = ob.expr
            val idx = when {
                e is Expr.Const && e.kind == Expr.Const.Kind.INTEGER -> e.text!!.toInt() - 1
                e is Expr.ColumnRef && e.qualifier == null -> columns.indexOfFirst { it.name == e.name }
                else -> -1
            }
            if (idx !in columns.indices) throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "ORDER BY on a UNION/INTERSECT/EXCEPT result must be on one of the result columns")
            Triple(BColumn(idx, columns[idx].type, columns[idx].name) as Bound, ob.descending, ob.nullsFirst ?: ob.descending)
        }
        val limit = st.limit?.let { a.coerce(a.bind(it, Scope.EMPTY), Int8, what = "LIMIT") }
        val offset = st.offset?.let { a.coerce(a.bind(it, Scope.EMPTY), Int8, what = "OFFSET") }
        return QueryPlan(columns) { ctx, snap ->
            val left = conv(l.run(ctx, snap), l.columns, ctx); val right = conv(r.run(ctx, snap), r.columns, ctx)
            fun key(row: Array<Any?>) = row.map { TypeSupport.key(it) }
            var rows: List<Array<Any?>> = when (so.op) {
                com.sunbeamforce.lethe.sql.SetOperator.UNION -> if (so.all) left + right else { val seen = HashSet<List<Any?>>(); (left + right).filter { seen.add(key(it)) } }
                com.sunbeamforce.lethe.sql.SetOperator.INTERSECT -> { val counts = HashMap<List<Any?>, Int>(); right.forEach { counts.merge(key(it), 1, Int::plus) }
                    val seen = HashSet<List<Any?>>(); left.filter { r0 -> val k = key(r0); if (so.all) (counts[k] ?: 0) > 0 && run { counts[k] = counts[k]!! - 1; true } else counts.containsKey(k) && seen.add(k) } }
                com.sunbeamforce.lethe.sql.SetOperator.EXCEPT -> { val counts = HashMap<List<Any?>, Int>(); right.forEach { counts.merge(key(it), 1, Int::plus) }
                    val seen = HashSet<List<Any?>>(); left.filter { r0 -> val k = key(r0); if (so.all) ((counts[k] ?: 0) <= 0) || run { counts[k] = counts[k]!! - 1; false } else !counts.containsKey(k) && seen.add(k) } }
            }
            if (order.isNotEmpty()) rows = sort(rows, order, ctx)
            page(rows, limit, offset, ctx, if (st.withTies) tieKey(order, ctx) else null)
        }
    }

    // ---- row locking (SELECT ... FOR UPDATE / NO KEY UPDATE / SHARE / KEY SHARE) ----------------------------------------------------------

    private class LockTarget(val table: Table, val mode: LockMode, val wait: Dml.WaitPolicy)
    private class LockSlot(val table: Table, val verIndex: Int, val offset: Int, val mode: LockMode, val wait: Dml.WaitPolicy)
    private class LockStage(val slots: List<LockSlot>, val recheck: Bound?)

    private var lockTargets: Map<String, LockTarget> = emptyMap()
    private var pendingLock: LockStage? = null

    private fun clauseName(m: LockStrength) = when (m) { LockStrength.UPDATE -> "FOR UPDATE"; LockStrength.NO_KEY_UPDATE -> "FOR NO KEY UPDATE"; LockStrength.SHARE -> "FOR SHARE"; LockStrength.KEY_SHARE -> "FOR KEY SHARE" }
    private fun lockMode(m: LockStrength) = when (m) { LockStrength.UPDATE -> LockMode.UPDATE; LockStrength.NO_KEY_UPDATE -> LockMode.NO_KEY_UPDATE; LockStrength.SHARE -> LockMode.SHARE; LockStrength.KEY_SHARE -> LockMode.KEY_SHARE }

    /** The names (alias, or table name without one) of the FROM items that may be locked, with a flag for tables on the nullable side of an outer join. */
    private fun fromNames(items: List<FromItem>): List<Triple<String, TableRef?, Boolean>> {
        val out = ArrayList<Triple<String, TableRef?, Boolean>>()
        fun walk(i: FromItem, nullable: Boolean) {
            when (i) {
                is TableRef -> out += Triple(i.alias ?: i.name.name, i, nullable)
                is SubSelect -> out += Triple(i.alias ?: "subquery", null, nullable)
                is FunctionRef -> out += Triple(i.alias ?: i.call.name.name, null, nullable)
                is XmlTableRef -> out += Triple(i.alias ?: "xmltable", null, nullable)
                is JsonTableRef -> out += Triple(i.alias ?: "json_table", null, nullable)
                is Join -> { walk(i.left, nullable || i.type == JoinType.RIGHT || i.type == JoinType.FULL); walk(i.right, nullable || i.type == JoinType.LEFT || i.type == JoinType.FULL) }
            }
        }
        items.forEach { walk(it, false) }
        return out
    }

    /**
     * A lock clause that names a subquery in FROM applies to the tables that subquery reads: the clause moves into the subquery. A function in FROM has no rows to lock.
     * Returns the rewritten statement, or null when no clause names such an item.
     */
    private fun pushLockIntoSubqueries(st: S.Select): S.Select? {
        val names = fromNames(st.from)
        if (names.none { it.second == null }) return null
        val pushedTo = HashSet<String>()
        val remaining = ArrayList<LockClause>()
        var from = st.from
        for (c in st.locking) {
            val chosen = if (c.of.isEmpty()) names else c.of.map { n -> names.firstOrNull { it.first == n } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" in ${clauseName(c.strength)} clause not found in FROM clause") }
            val targets = chosen.filter { it.second == null }
            fun rewrite(i: FromItem): FromItem = when (i) {
                is SubSelect -> if (targets.any { it.first == (i.alias ?: "subquery") }) i.copy(query = i.query.copy(locking = i.query.locking + LockClause(c.strength, emptyList(), c.wait))) else i
                is Join -> i.copy(left = rewrite(i.left), right = rewrite(i.right))
                else -> i
            }
            from = from.map(::rewrite)
            targets.forEach { pushedTo += it.first }
            val tables = chosen.filter { it.second != null }.map { it.first }
            if (c.of.isEmpty() && tables.isNotEmpty()) remaining += c.copy(of = tables)
            else if (c.of.isNotEmpty() && tables.isNotEmpty()) remaining += c.copy(of = tables)
        }
        return if (pushedTo.isEmpty()) null else st.copy(from = from, locking = remaining)
    }

    private fun resolveLocking(st: S.Select): Map<String, LockTarget> {
        val names = fromNames(st.from)
        val out = LinkedHashMap<String, LockTarget>()
        for (c in st.locking) {
            val chosen = if (c.of.isEmpty()) names else c.of.map { n -> names.firstOrNull { it.first == n } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" in ${clauseName(c.strength)} clause not found in FROM clause") }
            for ((name, ref, nullable) in chosen) {
                if (ref == null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "${clauseName(c.strength)} on a subquery or function in FROM is not supported yet")
                val rel = relationNamed(ref.name)
                if (rel !is Table) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "${clauseName(c.strength)} cannot be applied to \"${ref.name.name}\" (not a table)")
                if (nullable) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "${clauseName(c.strength)} cannot be applied to the nullable side of an outer join")
                val mode = lockMode(c.strength)
                val wait = when (c.wait) { LockWait.NOWAIT -> Dml.WaitPolicy.NOWAIT; LockWait.SKIP_LOCKED -> Dml.WaitPolicy.SKIP; else -> Dml.WaitPolicy.WAIT }
                val prev = out[name]
                out[name] = if (prev == null || mode.ordinal > prev.mode.ordinal) LockTarget(rel, mode, if (prev != null && prev.wait != Dml.WaitPolicy.WAIT) prev.wait else wait) else prev
            }
        }
        return out
    }

    /** Locks the rows of the result in output order, as Postgres's LockRows node does: below LIMIT, so skipped rows do not count and offset rows are locked too. */
    private fun lockRows(rows: List<Array<Any?>>, stage: LockStage, need: Long?, ctx: EvalContext): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        for (row in rows) {
            if (need != null && out.size >= need) break
            var cur = row; var ok = true; var changed = false
            for (slot in stage.slots) {
                val v = cur[slot.verIndex] as RowVersion
                val res = dml.lockRow(slot.table, v, slot.mode, false, slot.wait) ?: run { ok = false; null } ?: break
                if (res !== v) { cur = cur.copyOf(); System.arraycopy(res.values, 0, cur, slot.offset, res.values.size); cur[slot.verIndex] = res; changed = true }
            }
            if (ok && changed && stage.recheck != null && stage.recheck.eval(cur, ctx) != true) ok = false      // the row changed while we waited: does it still qualify?
            if (ok) out += cur
        }
        return out
    }

    fun planSelect(st0: S.Select, a: Analyzer, outer: Scope? = null): QueryPlan {
        if (st0.with.isNotEmpty()) {
            val saved = ctes
            try {
                val mark = pending.size
                ctes = registerCtes(st0, a, outer)
                val mine = pending.drop(mark).also { while (pending.size > mark) pending.removeAt(pending.size - 1) }
                val p = planSelect(st0.copy(with = emptyList(), withRecursive = false), a, outer)
                return if (mine.isEmpty()) p else QueryPlan(p.columns) { ctx, snap -> runModifying(mine, ctx); p.run(ctx, snap) }
            } finally { ctes = saved }
        }
        if (st0.setOp != null) { a.subqueryPlanner = { q, sc -> planSelect(q, Analyzer(s.session, a.paramTypes), sc) }; return planSetOp(st0, a, outer) }
        if (st0.locking.isNotEmpty()) pushLockIntoSubqueries(st0)?.let { return planSelect(it, a, outer) }
        val lockSpec = if (st0.locking.isEmpty()) null else resolveLocking(st0)
        val savedTargets = lockTargets; lockTargets = lockSpec ?: emptyMap()
        val savedPushdown = pushdown; pushdown = emptyMap()
        val savedEnclosing = enclosing; enclosing = outer
        try { return planSelectBody(st0, a, outer, lockSpec) } finally { lockTargets = savedTargets; pushdown = savedPushdown; enclosing = savedEnclosing }
    }

    private fun planSelectBody(st0: S.Select, a: Analyzer, outer: Scope?, lockSpec: Map<String, LockTarget>?): QueryPlan {
        val st = st0
        if (st.withTies) {
            if (st.orderBy.isEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "WITH TIES cannot be specified without ORDER BY clause")
            if (st.locking.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "FOR UPDATE/SHARE cannot be used with FETCH FIRST ... WITH TIES")
        }
        a.subqueryPlanner = { q, sc -> planSelect(q, Analyzer(s.session, a.paramTypes), sc).also { } }
        val valueRows = st.values
        if (valueRows != null) return planValues(valueRows, a)
        val multi = st.from.size > 1
        pushdown = pushdownFor(st.from, st.where)
        val from: FromPlan?; val filter: Bound?
        if (multi) { val (fp, _) = planFromWhere(st.from, st.where, a, outer); from = fp; filter = null }
        else { from = planFromList(st.from, a); filter = null }
        val scope = (from?.scope ?: Scope.EMPTY).withParent(outer)
        val whereFilter = if (multi) null else st.where?.let { a.boolean(a.bind(it, scope)) }
        val aggregate = st.groupBy.isNotEmpty() || st.having != null || st.items.any { it is SelectItem.Item && containsAggregate(it.expr) } || st.orderBy.any { containsAggregate(it.expr) }
        if (lockSpec != null) {
            val what = clauseName(st.locking.first().strength)
            when {
                st.distinct -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not allowed with DISTINCT clause")
                st.groupBy.isNotEmpty() || st.having != null -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not allowed with GROUP BY clause")
                aggregate -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not allowed with aggregate functions")
                st.items.any { it is SelectItem.Item && containsWindow(it.expr) } -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not allowed with window functions")
                st.items.any { it is SelectItem.Item && containsSrf(it.expr) } -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not allowed with set-returning functions in the target list")
            }
            pendingLock = LockStage(lockSpec.map { (name, tgt) ->
                val ver = scope.columns.indexOfFirst { it.name == "\$ver" && it.qualifier == name }
                LockSlot(tgt.table, ver, ver - tgt.table.columns.size, tgt.mode, tgt.wait)
            }, whereFilter)      // a re-check of the filter after a wait is only done for a single-table FROM; a joined row keeps the qualifying join it was found with
        }
        val limit = st.limit?.let { a.coerce(a.bind(it, scope), Int8, what = "LIMIT") }
        val offset = st.offset?.let { a.coerce(a.bind(it, scope), Int8, what = "OFFSET") }
        // a WHERE that pins a unique key of a single table reads just that key's versions
        val only = st.from.singleOrNull() as? TableRef
        val probeTable = only?.takeIf { it.name.schema != null || !ctes.containsKey(it.name.name) }?.let { relationNamed(it.name) as? Table }?.takeIf { it.partitionKey == null && !s.rls.applies(it) }          // a table filtered by row level security is read through its scan, which applies the policies; a partitioned table has no index of its own: its partitions are probed one by one
        val probe = if (probeTable != null && !multi && !s.usesSystemColumns) IndexProbe.plan(probeTable, st.where, a, scope) else null
        val locked = only != null && lockTargets[only.alias ?: only.name.name] != null
        val input: (EvalContext, Snapshot) -> List<Array<Any?>> = { ctx, snap ->
            val rows = probe?.invoke(ctx)?.filter { ctx.env.tick(); it.visibleTo(snap) }?.map { if (locked) cat(it.values, arrayOf<Any?>(it)) else it.values }
                       ?: from?.rows?.invoke(ctx, snap) ?: listOf(emptyArray())
            if (whereFilter == null) rows else rows.filter { whereFilter.eval(it, ctx) == true }
        }
        return if (aggregate) planAggregate(st, a, scope, input, limit, offset) else planPlain(st, a, scope, input, limit, offset)
    }

    /** The ORDER BY values of a row, for FETCH ... WITH TIES: rows whose values equal the last returned row's are returned too. */
    private fun tieKey(order: List<Triple<Bound, Boolean, Boolean>>, ctx: EvalContext): ((Array<Any?>) -> List<Any?>) =
        { r -> order.map { TypeSupport.key(it.first.eval(r, ctx)) } }

    private fun page(rows: List<Array<Any?>>, limit: Bound?, offset: Bound?, ctx: EvalContext, ties: ((Array<Any?>) -> List<Any?>)? = null): List<Array<Any?>> {
        val lo = (offset?.eval(emptyArray(), ctx) as Long?)?.also { if (it < 0) throw PgException("2201X", "OFFSET must not be negative") } ?: 0L
        val hi = (limit?.eval(emptyArray(), ctx) as Long?)?.also { if (it < 0) throw PgException("2201W", "LIMIT must not be negative") }
        var seq = rows.asSequence().drop(lo.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (hi != null) seq = seq.take(hi.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val taken = seq.toList()
        if (ties == null || hi == null || taken.size.toLong() < hi || taken.isEmpty()) return taken
        val last = ties(taken.last())
        val rest = rows.drop(lo.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() + taken.size).takeWhile { ties(it) == last }
        return taken + rest
    }

    /** Computes window function columns: each input row is extended with one value per window call, in call order. */
    private fun applyWindows(rows: List<Array<Any?>>, w: WindowContext, ctx: EvalContext): List<Array<Any?>> = Windows.apply(rows, w, ctx)

    private fun expandSrfs(rows: List<Array<Any?>>, c: SrfContext, ctx: EvalContext): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>(); val width = c.inputWidth
        for (r in rows) {
            val lists = c.calls.map { it.gen(r, ctx) }
            val n = lists.maxOfOrNull { it.size } ?: 0
            for (i in 0 until n) { val e = r.copyOf(width + c.calls.size); lists.forEachIndexed { j, l -> e[width + j] = l.getOrNull(i) }; out += e }
        }
        return out
    }

    private fun planPlain(st: S.Select, a: Analyzer, scope: Scope, input: (EvalContext, Snapshot) -> List<Array<Any?>>, limit: Bound?, offset: Bound?): QueryPlan {
        val hasWindow = st.items.any { it is SelectItem.Item && containsWindow(it.expr) } || st.orderBy.any { containsWindow(it.expr) }
        val wctx = if (hasWindow) WindowContext(scope.columns.size) else null
        val hasSrf = st.items.any { it is SelectItem.Item && containsSrf(it.expr) }
        val sctx = if (hasSrf) SrfContext(scope.columns.size) else null
        if (wctx != null && sctx != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "set-returning functions together with window functions are not supported yet")
        a.windows = wctx; a.srfs = sctx
        val rawInput = input
        val extended: (EvalContext, Snapshot) -> List<Array<Any?>> = when {
            wctx != null -> { ctx, snap -> applyWindows(rawInput(ctx, snap), wctx, ctx) }
            sctx != null -> { ctx, snap -> expandSrfs(rawInput(ctx, snap), sctx, ctx) }
            else -> rawInput
        }
        return planPlain0(st, a, scope, extended, limit, offset).also { a.windows = null; a.srfs = null }
    }

    private fun planPlain0(st: S.Select, a: Analyzer, scope: Scope, input: (EvalContext, Snapshot) -> List<Array<Any?>>, limit: Bound?, offset: Bound?): QueryPlan {
        val targets = expandItems(st.items, scope, a)
        val columns = targets.map { ColumnInfo(it.first, it.second.type, (it.second as? BConst)?.untyped == true, it.second.collation) }
        val projections = targets.map { it.second }
        if (st.distinct) targets.forEach { requireEquality(it.second.type) }
        if (st.distinct) {
            // DISTINCT: dedupe the projected rows, then order by output columns
            val order = st.orderBy.map { ob -> Triple(outputOrder(ob.expr, st, targets), ob.descending, ob.nullsFirst ?: ob.descending) }
            return QueryPlan(columns) { ctx, snap ->
                val seen = HashSet<List<Any?>>()
                var rows = input(ctx, snap).map { r -> Array(projections.size) { projections[it].eval(r, ctx) } }.filter { seen.add(it.map { v -> TypeSupport.key(v) }) }
                if (order.isNotEmpty()) rows = sort(rows, order.map { Triple(BColumn(it.first, columns[it.first].type, columns[it.first].name) as Bound, it.second, it.third) }, ctx)
                page(rows, limit, offset, ctx, if (st.withTies) tieKey(order.map { Triple(BColumn(it.first, columns[it.first].type, columns[it.first].name) as Bound, it.second, it.third) }, ctx) else null)
            }
        }
        val order = st.orderBy.map { ob -> Triple(orderBound(ob.expr, targets, a, scope).also { requireOrdering(it.type) }, ob.descending, ob.nullsFirst ?: ob.descending) }
        // DISTINCT ON (exprs): after ordering, the first row for each value of the expressions; they must lead the ORDER BY
        val on = st.distinctOn.map { orderBound(it, targets, a, scope) }
        if (st.distinctOn.isNotEmpty() && st.orderBy.isNotEmpty()) {
            val lead = st.orderBy.take(st.distinctOn.size).map { it.expr }
            if (lead.size < st.distinctOn.size || !lead.containsAll(st.distinctOn) || !st.distinctOn.containsAll(lead))
                throw PgException("42P10", "SELECT DISTINCT ON expressions must match initial ORDER BY expressions")
        }
        val lock = pendingLock; pendingLock = null
        return QueryPlan(columns) { ctx, snap ->
            var rows = input(ctx, snap)
            if (order.isNotEmpty()) rows = sort(rows, order, ctx)
            if (on.isNotEmpty()) { val seen = HashSet<List<Any?>>(); rows = rows.filter { r -> seen.add(on.map { TypeSupport.key(it.eval(r, ctx)) }) } }
            if (lock != null) rows = lockRows(rows, lock, limit?.let { (it.eval(emptyArray(), ctx) as Long?)?.let { l -> l + ((offset?.eval(emptyArray(), ctx) as Long?) ?: 0L) } }, ctx)
            page(rows, limit, offset, ctx, if (st.withTies) tieKey(order, ctx) else null).map { r -> Array(projections.size) { projections[it].eval(r, ctx) } }
        }
    }

    /** ORDER BY target: an output position, an output name, or an expression over the input row. */
    private fun orderBound(e: Expr, targets: List<Pair<String, Bound>>, a: Analyzer, scope: Scope): Bound = when {
        e is Expr.Const && e.kind == Expr.Const.Kind.INTEGER -> targets.getOrNull(e.text!!.toInt() - 1)?.second ?: throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "ORDER BY position ${e.text} is not in select list")
        e is Expr.ColumnRef && e.qualifier == null && targets.count { it.first == e.name } == 1 -> targets.first { it.first == e.name }.second
        else -> a.bind(e, scope)
    }

    private fun outputOrder(e: Expr, st: S.Select, targets: List<Pair<String, Bound>>): Int = when {
        e is Expr.Const && e.kind == Expr.Const.Kind.INTEGER -> (e.text!!.toInt() - 1).also { if (it !in targets.indices) throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "ORDER BY position ${e.text} is not in select list") }
        e is Expr.ColumnRef && e.qualifier == null && targets.any { it.first == e.name } -> targets.indexOfFirst { it.first == e.name }
        else -> st.items.filterIsInstance<SelectItem.Item>().indexOfFirst { it.expr == e }.takeIf { it >= 0 } ?: throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "for SELECT DISTINCT, ORDER BY expressions must appear in select list")
    }

    /** The columns of FROM tables whose primary (or not-null unique) key is entirely among the GROUP BY columns. */
    private fun functionalDependents(st: S.Select, scope: Scope, groupExprs: List<Expr>): List<Expr> {
        val refs = ArrayList<TableRef>()
        fun walk(i: FromItem) { when (i) { is TableRef -> refs += i; is Join -> { walk(i.left); walk(i.right) }; else -> {} } }
        st.from.forEach(::walk)
        val grouped = HashSet<Int>()
        for (g in groupExprs) if (g is Expr.ColumnRef) try { grouped += scope.resolve(g.qualifier, g.name).index } catch (e: PgException) { }
        val out = ArrayList<Expr>()
        for (ref in refs) {
            val rel = try { relationNamed(ref.name) as? Table } catch (e: PgException) { null } ?: continue
            val q = ref.alias ?: ref.name.name
            fun idx(c: String) = try { scope.resolve(q, c).index } catch (e: PgException) { -1 }
            val keyed = rel.constraints.any { k -> k.keyExprs == null && k.where == null && !k.isIndex && k.columns.isNotEmpty() && k.columns.all { ci -> (k.primary || rel.columns[ci].notNull) && idx(rel.columns[ci].name).let { it >= 0 && it in grouped } } }
            if (keyed) for (c in rel.columns) { val i = idx(c.name); if (i >= 0 && i !in grouped) out += Expr.ColumnRef(q, c.name) }
        }
        return out
    }

    /** The expressions named in GROUP BY and the grouping sets they define (as indices into that list): sets multiply out across the comma-separated items. */
    private fun expandGroupingSets(items: List<Expr>, resolve: (Expr) -> Expr): Pair<List<Expr>, List<List<Int>>> {
        val exprs = ArrayList<Expr>()
        fun idx(e: Expr): Int { val r = resolve(e); val i = exprs.indexOf(r); if (i >= 0) return i; exprs += r; return exprs.size - 1 }
        fun unit(e: Expr): List<Int> = if (e is Expr.RowCtor) e.args.map(::idx) else listOf(idx(e))
        fun expand(e: Expr): List<List<Int>> = when {
            e is Expr.GroupingSets && e.kind == "EMPTY" -> listOf(emptyList())
            e is Expr.GroupingSets && e.kind == "ROLLUP" -> { val u = e.content.map(::unit); (u.size downTo 0).map { k -> u.take(k).flatten() } }
            e is Expr.GroupingSets && e.kind == "CUBE" -> {
                val u = e.content.map(::unit); val n = u.size
                (0 until (1 shl n)).map { m -> (0 until n).filter { (m shr (n - 1 - it)) and 1 == 1 }.flatMap { u[it] } }.sortedByDescending { it.size }
            }
            e is Expr.GroupingSets -> e.content.flatMap { c -> if (c is Expr.GroupingSets) expand(c) else listOf(unit(c)) }
            else -> listOf(unit(e))
        }
        var sets: List<List<Int>> = listOf(emptyList())
        for (item in items) { val part = expand(item); sets = sets.flatMap { s -> part.map { p -> (s + p).distinct() } } }
        return exprs to sets
    }

    private fun planAggregate(st: S.Select, a: Analyzer, scope: Scope, input: (EvalContext, Snapshot) -> List<Array<Any?>>, limit: Bound?, offset: Bound?): QueryPlan {
        if (st.distinctOn.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "DISTINCT ON together with aggregation is not supported yet")
        fun resolveItem(g: Expr): Expr =
            if (g is Expr.Const && g.kind == Expr.Const.Kind.INTEGER) (st.items.filterIsInstance<SelectItem.Item>().getOrNull(g.text!!.toInt() - 1)?.expr ?: throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "GROUP BY position ${g.text} is not in select list"))
            else if (g is Expr.ColumnRef && g.qualifier == null && scope.columns.none { it.name == g.name && !it.hidden }) (st.items.filterIsInstance<SelectItem.Item>().firstOrNull { it.alias == g.name }?.expr ?: g)
            else g
        val usesSets = st.groupBy.any { it is Expr.GroupingSets }
        val expansion = if (usesSets) expandGroupingSets(st.groupBy, ::resolveItem) else null
        val groupBound0 = if (expansion != null) expansion.first.map { e -> e to a.defaultType(a.bind(e, scope)) } else st.groupBy.map { g -> val e = resolveItem(g); e to a.defaultType(a.bind(e, scope)) }
        // grouping by a table's whole primary key (or a unique key of not-null columns) makes its other columns dependent: they join the grouping as extra keys
        val dependents = if (usesSets) emptyList() else functionalDependents(st, scope, groupBound0.map { it.first })
        groupBound0.forEach { requireEquality(it.second.type) }
        val groupBound = groupBound0 + dependents.map { it to a.defaultType(a.bind(it, scope)) } + (if (usesSets) listOf(Expr.Const(Expr.Const.Kind.STRING, "grouping set mask") to (BConst(0L, Int8) as Bound)) else emptyList())
        val g = Grouping(scope, groupBound.map { it.first }, groupBound.map { it.second.type })
        if (usesSets) g.setExprCount = groupBound0.size
        a.grouping = g
        val wctx = WindowContext(0); a.windows = wctx
        try {
            val items: List<Pair<String, Bound>> = st.items.flatMap { item ->
                when (item) {
                    is SelectItem.Star -> starColumns(item, scope).map { it.name to a.bind(Expr.ColumnRef(it.qualifier, it.name), scope) }
                    is SelectItem.Item -> if (item.expr is Expr.FieldStar) fieldStar(item.expr as Expr.FieldStar, scope, a) else listOf((item.alias ?: label(item.expr)) to a.shown(a.defaultType(a.bind(item.expr, scope))))
                }
            }
            val having = st.having?.let { a.boolean(a.bind(it, scope)) }
            val order = st.orderBy.map { ob ->
                val e = ob.expr
                val b = when {
                    e is Expr.Const && e.kind == Expr.Const.Kind.INTEGER -> items.getOrNull(e.text!!.toInt() - 1)?.second ?: throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "ORDER BY position ${e.text} is not in select list")
                    e is Expr.ColumnRef && e.qualifier == null && items.count { it.first == e.name } == 1 && g.slotOf(e) == null -> items.first { it.first == e.name }.second
                    else -> a.bind(e, scope)
                }
                Triple(b, ob.descending, ob.nullsFirst ?: ob.descending)
            }
            val columns = items.map { ColumnInfo(it.first, it.second.type, (it.second as? BConst)?.untyped == true, it.second.collation) }
            val projections = items.map { it.second }
            val aggs = g.aggs.toList(); val groupCount = groupBound.size
            wctx.inputWidth = groupCount + aggs.size
            val groupExprs = groupBound.map { it.second }
            val distinct = st.distinct
            val sets: List<List<Int>>? = expansion?.second
            val realCount = groupBound0.size
            return QueryPlan(columns) { ctx, snap ->
                val inputRows = if (sets != null) input(ctx, snap) else null
                var rows: List<Array<Any?>>
                if (sets == null) {
                    val groups = LinkedHashMap<List<Any?>, Pair<Array<Any?>, Array<Accumulator>>>()
                    for (r in input(ctx, snap)) {
                        val key = Array(groupCount) { groupExprs[it].eval(r, ctx) }
                        val entry = groups.getOrPut(key.map { TypeSupport.key(it) }) { key to Array(aggs.size) { aggs[it].newAccumulator() } }
                        for ((i, spec) in aggs.withIndex()) spec.input(r, ctx)?.let { entry.second[i].add(it) }
                    }
                    if (groups.isEmpty() && groupCount == 0) groups[emptyList()] = emptyArray<Any?>() to Array(aggs.size) { aggs[it].newAccumulator() }
                    rows = groups.values.map { (key, accs) -> Array(groupCount + aggs.size) { if (it < groupCount) key[it] else accs[it - groupCount].result() } }
                } else {
                    // one grouping pass per set; the expressions a set leaves out are NULL in its rows, and the last slot says which were left out
                    val all = ArrayList<Array<Any?>>()
                    for (set in sets) {
                        val inSet = BooleanArray(realCount).also { m -> set.forEach { m[it] = true } }
                        var mask = 0L; for (i in 0 until realCount) if (!inSet[i]) mask = mask or (1L shl i)
                        val groups = LinkedHashMap<List<Any?>, Pair<Array<Any?>, Array<Accumulator>>>()
                        for (r in inputRows!!) {
                            val key = Array(groupCount) { if (it < realCount && inSet[it]) groupExprs[it].eval(r, ctx) else if (it == groupCount - 1) mask else null }
                            val entry = groups.getOrPut(key.map { TypeSupport.key(it) }) { key to Array(aggs.size) { aggs[it].newAccumulator() } }
                            for ((i, spec) in aggs.withIndex()) spec.input(r, ctx)?.let { entry.second[i].add(it) }
                        }
                        if (groups.isEmpty() && set.isEmpty()) groups[emptyList()] = Array<Any?>(groupCount) { if (it == groupCount - 1) mask else null } to Array(aggs.size) { aggs[it].newAccumulator() }
                        groups.values.mapTo(all) { (key, accs) -> Array(groupCount + aggs.size) { if (it < groupCount) key[it] else accs[it - groupCount].result() } }
                    }
                    rows = all
                }
                if (having != null) rows = rows.filter { having.eval(it, ctx) == true }
                if (wctx.calls.isNotEmpty()) rows = Windows.apply(rows, wctx, ctx)      // window functions run over the grouped rows
                if (order.isNotEmpty() && !distinct) rows = sort(rows, order, ctx)
                var projected = rows.map { r -> Array(projections.size) { projections[it].eval(r, ctx) } }
                if (distinct) { val seen = HashSet<List<Any?>>(); projected = projected.filter { seen.add(it.map { v -> TypeSupport.key(v) }) } }
                if (st.withTies && distinct) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "FETCH FIRST ... WITH TIES on a grouped DISTINCT query is not supported yet")
                // the ORDER BY keys belong to the grouped rows, the page is cut from the projected ones: remember which key goes with which row
                val keys = if (st.withTies) java.util.IdentityHashMap<Array<Any?>, List<Any?>>().also { m -> projected.forEachIndexed { i, p -> m[p] = tieKey(order, ctx)(rows[i]) } } else null
                page(projected, limit, offset, ctx, keys?.let { m -> { r: Array<Any?> -> m.getValue(r) } })
            }
        } finally { a.grouping = null; a.windows = null }
    }

    private fun sort(rows: List<Array<Any?>>, order: List<Triple<Bound, Boolean, Boolean>>, ctx: EvalContext): List<Array<Any?>> {
        val keyed = rows.map { r -> Pair(r, Array(order.size) { order[it].first.eval(r, ctx) }) }
        val cmp = Comparator<Pair<Array<Any?>, Array<Any?>>> { x, y ->
            for (i in order.indices) {
                val (_, desc, nullsFirst) = order[i]
                val p = x.second[i]; val q = y.second[i]
                val c = when { p == null && q == null -> 0; p == null -> if (nullsFirst) -1 else 1; q == null -> if (nullsFirst) 1 else -1; else -> TypeSupport.compare(p, q, order[i].first.collation).let { if (desc) -it else it } }
                if (c != 0) return@Comparator c
            }
            0
        }
        return keyed.sortedWith(cmp).map { it.first }
    }

    private fun planValues(rows: List<List<Expr>>, a: Analyzer): QueryPlan {
        val bound = rows.map { r -> r.map { a.bind(it, Scope.EMPTY) } }
        val width = bound[0].size
        if (bound.any { it.size != width }) throw PgException(SqlState.SYNTAX_ERROR, "VALUES lists must all be the same length")
        val types = (0 until width).map { c -> var t: PgType = UnknownType; for (r in bound) if (r[c].type !== UnknownType) t = TypeSupport.commonType(t, r[c].type) ?: throw PgException(SqlState.DATATYPE_MISMATCH, "VALUES types ${t.name} and ${r[c].type.name} cannot be matched"); if (t === UnknownType) Text else t }
        val coerced = bound.map { r -> r.mapIndexed { c, b -> a.coerce(b, types[c]) } }
        return QueryPlan(types.mapIndexed { i, t -> ColumnInfo("column${i + 1}", t) }) { ctx, _ -> coerced.map { r -> Array(r.size) { r[it].eval(emptyArray(), ctx) } } }
    }
}
