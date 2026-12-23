// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.LockEntry
import com.sunbeamforce.lethe.engine.storage.LockMode
import com.sunbeamforce.lethe.engine.storage.LockWaiter
import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.storage.TransactionManager
import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.SelectItem
import com.sunbeamforce.lethe.sql.TableRef
import com.sunbeamforce.lethe.sql.Statement as S

/** Concatenates two rows (the target row followed by a joined or `excluded` row). */
internal fun cat(a: Array<Any?>, b: Array<Any?>): Array<Any?> { val r = arrayOfNulls<Any?>(a.size + b.size); System.arraycopy(a, 0, r, 0, a.size); System.arraycopy(b, 0, r, a.size, b.size); return r }

/** INSERT, UPDATE and DELETE with the row-level rules: NOT NULL, CHECK, UNIQUE, FOREIGN KEY, identity columns and READ COMMITTED row write waits. */
internal class Dml(private val s: EngineSession) {
    /** A value taken from a query into a column: converted as an assignment, by the user cast of the pair of types when there is one. */
    private fun convertAssigned(x: Any, from: PgType, to: PgType, ctx: EvalContext): Any? {
        s.casts.find(from, to)?.let { uc ->
            if (uc.context == 'e') throw PgException(SqlState.DATATYPE_MISMATCH, "expression is of type ${TypeSupport.display(from)} but should be ${TypeSupport.display(to)}")
            return s.casts.bind(Analyzer(s.session), uc, BConst(x, from), false).eval(emptyArray(), ctx)
        }
        return BCast.convert(x, from, to, true, ctx.env.session)
    }

    private val db get() = s.db
    private val mgr get() = s.mgr
    private val xid get() = s.currentXid
    private fun own(x: Long) = s.isOwn(x)

    class DmlPlan(val columns: List<ColumnInfo>?, val run: (EvalContext) -> Result)

    // ---- planning ---------------------------------------------------------------------------------------------------------------------

    /** While the statement is on an updatable view: the base table, and how the view's column names map onto it. */
    private var vt: ViewTarget? = null
    private fun nameScope(t: Table, alias: String?): Scope = vt?.nameScope(alias) ?: Queries.scopeOf(t, alias)
    private fun colIndex(t: Table, name: String, op: String): Int {
        val v = vt ?: return t.columnIndex(name)
        val c = v.columns.firstOrNull { it.name == name } ?: return -1
        if (c.index < 0) throw PgException("0A000", "cannot ${if (op == "INSERT") "insert into" else "update"} column \"$name\" of view \"${v.viewName}\"").withDetail("View columns that are not columns of their base relation are not updatable.")
        return c.index
    }
    private fun conj(x: Bound?, y: Bound?): Bound? = if (x == null) y else if (y == null) x else BAnd(listOf(x, y))

    private fun returning(items: List<SelectItem>, t: Table, alias: String?, a: Analyzer, on: OldNew? = null): Pair<List<ColumnInfo>?, List<Bound>> {
        if (items.isEmpty()) return null to emptyList()
        val targets = Queries.expandItems(items, on?.scope ?: nameScope(t, alias), a)
        return targets.map { ColumnInfo(it.first, it.second.type) } to targets.map { it.second }
    }

    /**
     * PostgreSQL 18 lets RETURNING read the row as it was (`old`) and as it is (`new`; the names can be changed with `WITH (OLD AS o, NEW AS n)`). The scope adds both
     * images of the table's columns after the plan's own row ([base] slots); [row] builds the row RETURNING is evaluated on. Null before 18.
     */
    private class OldNew(val scope: Scope, val base: Int, val width: Int, val hasOld: Boolean, val hasNew: Boolean) {
        fun row(row: Array<Any?>, old: Array<Any?>?, new: Array<Any?>?): Array<Any?> {
            val out = arrayOfNulls<Any?>(base + 2 * width + 2)
            System.arraycopy(row, 0, out, 0, minOf(row.size, base))
            if (old != null) { System.arraycopy(old, 0, out, base, minOf(old.size, width)); out[base + 2 * width] = true }
            if (new != null) { System.arraycopy(new, 0, out, base + width, minOf(new.size, width)); out[base + 2 * width + 1] = true }
            return out
        }
    }

    private fun oldNew(t: Table, base: Scope, names: Pair<String?, String?>?, returningItems: List<SelectItem>): OldNew? {
        if (s.engine.version.major < 18 || returningItems.isEmpty()) return null
        val o = names?.first ?: "old"; val n = names?.second ?: "new"
        // `WITH (OLD AS new)` names the old row "new": the default name of the new row is then taken, and the other way round
        val dropNew = o == n && names?.first != null && names.second == null
        val dropOld = o == n && names?.second != null && names.first == null
        val nBase = (base.columns.maxOfOrNull { it.index } ?: -1) + 1
        val w = t.columns.size
        val extra = ArrayList<ScopeColumn>()
        if (!dropOld) { t.columns.forEachIndexed { i, c -> extra += ScopeColumn(o, c.name, c.type, nBase + i, hidden = true, pseudo = true) }; extra += ScopeColumn(o, OLD_NEW_PRESENT, Bool, nBase + 2 * w, hidden = true, pseudo = true) }
        if (!dropNew) { t.columns.forEachIndexed { i, c -> extra += ScopeColumn(n, c.name, c.type, nBase + w + i, hidden = true, pseudo = true) }; extra += ScopeColumn(n, OLD_NEW_PRESENT, Bool, nBase + 2 * w + 1, hidden = true, pseudo = true) }
        return OldNew(Scope(base.columns + extra), nBase, w, !dropOld, !dropNew)
    }

    private fun resultFor(tag: String, count: Long, cols: List<ColumnInfo>?, rows: List<Array<Any?>>): Result = if (cols == null) Result.Command(tag, count) else Result.Rows(cols, rows, tag)

    /** CHECK constraints of [t] bound once per plan. */
    private fun boundChecks(t: Table, a: Analyzer): List<Pair<CheckConstraint, Bound>> = t.checks.map { it to a.boolean(a.bind(it.expr, Queries.scopeOf(t, null))) }

    private fun enableSubqueries(a: Analyzer) { a.subqueryPlanner = { q, sc -> Queries(s, this).planSelect(q, Analyzer(s.session, a.paramTypes), sc) } }

    private fun generatedColumns(t: Table, a: Analyzer): List<Pair<Int, Bound>> {
        val scope = Queries.scopeOf(t, null)
        return t.columns.mapIndexedNotNull { i, c -> c.generated?.let { g -> i to a.coerce(a.bind(g, scope), c.type, assignment = true, deferDomainChecks = true, what = "column \"${c.name}\"") } }
    }

    private fun applyGenerated(vals: Array<Any?>, gens: List<Pair<Int, Bound>>, ctx: EvalContext) { for ((i, b) in gens) vals[i] = b.eval(vals, ctx) }

    private fun generatedExplicit(t: Table, col: Int): Nothing =
        throw PgException(SqlState.GENERATED_ALWAYS, "cannot insert a non-DEFAULT value into column \"${t.columns[col].name}\"").withDetail("Column \"${t.columns[col].name}\" is a generated column.")

    /** The CTEs of the DML statement being planned; the queries it plans (subqueries, FROM items) can read them. */
    internal var ctes: Map<String, Queries.CteDef> = emptyMap()
    private fun <T> withCtes(with: List<S.Cte>, recursive: Boolean, a: Analyzer, body: () -> T): T {
        if (with.isEmpty()) return body()
        val saved = ctes
        val q = Queries(s, this)
        try { ctes = q.registerFor(with, recursive, a); val result = body(); val pending = q.takePending()
            if (pending.isEmpty() || result !is DmlPlan) return result
            @Suppress("UNCHECKED_CAST") return DmlPlan(result.columns) { ctx -> Queries.runModifying(pending, ctx); result.run(ctx) } as T
        } finally { ctes = saved }
    }

    fun planModifying(st: S, a: Analyzer): DmlPlan = when (st) { is S.Insert -> planInsert(st, a); is S.Update -> planUpdate(st, a); is S.Delete -> planDelete(st, a); is S.Merge -> planMerge(st, a); else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "this kind of statement in WITH is not supported") }

    private fun <T> withView(v: ViewTarget, body: () -> T): T { val saved = vt; vt = v; try { return body() } finally { vt = saved } }
    private fun hasInstead(v: View, op: String) = v.triggers.any { it.enabled && it.timing == "INSTEAD" && op in it.events }
    private fun checkOptionFailed(v: ViewTarget, t: Table, vals: Array<Any?>) = PgException("44000", "new row violates check option for view \"${v.viewName}\"").withDetail("Failing row contains (${fmt(t, vals)}).")

    fun planInsert(st: S.Insert, a: Analyzer): DmlPlan = withCtes(st.with, st.withRecursive, a) {
        val view = dmlRelation(st.table) as? View
        if (view == null) planInsert0(st, a)
        else if (hasInstead(view, "INSERT")) insteadInsert(view, st, a)
        else { s.enforce.requireWrite(view, 'a', st.columns); val target = UpdatableViews.resolve(s, view, "INSERT"); s.enforce.asViewOwner(view) { withView(target) { planInsert0(st.copy(table = QName(target.table.schema, target.table.name)), a) } } }
    }
    fun planUpdate(st: S.Update, a: Analyzer): DmlPlan = withCtes(st.with, st.withRecursive, a) {
        val view = dmlRelation(st.table.name) as? View
        if (view != null) return@withCtes if (hasInstead(view, "UPDATE")) insteadUpdate(view, st, a)
            else { s.enforce.requireWrite(view, 'w', st.set.map { it.column }); s.enforce.requireReadColumns(view, s.enforce.columnsMentioned(view, st.where, st.returning, st.set.map { it.value }, st.from)); val target = UpdatableViews.resolve(s, view, "UPDATE"); s.enforce.asViewOwner(view) { withView(target) { planUpdate0(st.copy(table = TableRef(QName(target.table.schema, target.table.name), st.table.alias ?: view.name)), a, null) } } }
        val t = dmlTable(st.table.name)
        if (t.partitionKey == null && !st.table.only && t.inheritChildren.isNotEmpty())
            overPartitions("UPDATE", t.inheritanceTree().map { x -> planUpdate0(inheritedTarget(st, t, x), a, null) })
        else if (t.partitionKey == null || t.leaves().isEmpty()) planUpdate0(st, a, null)
        else {
            val moved = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RowVersion, Boolean>())          // rows this statement moved into another partition must not be updated again there
            val plan = overPartitions("UPDATE", t.leaves().map { leaf -> planUpdate0(st.copy(table = TableRef(QName(leaf.schema, leaf.name), st.table.alias ?: t.name)), a, t, moved) })
            DmlPlan(plan.columns) { ctx -> moved.clear(); plan.run(ctx) }
        }
    }
    fun planDelete(st: S.Delete, a: Analyzer): DmlPlan = withCtes(st.with, st.withRecursive, a) {
        val view = dmlRelation(st.table.name) as? View
        if (view != null) return@withCtes if (hasInstead(view, "DELETE")) insteadDelete(view, st, a)
            else { s.enforce.requireWrite(view, 'd'); s.enforce.requireReadColumns(view, s.enforce.columnsMentioned(view, st.where, st.returning, st.using)); val target = UpdatableViews.resolve(s, view, "DELETE"); s.enforce.asViewOwner(view) { withView(target) { planDelete0(st.copy(table = TableRef(QName(target.table.schema, target.table.name), st.table.alias ?: view.name)), a) } } }
        val t = dmlTable(st.table.name)
        if (t.partitionKey == null && !st.table.only && t.inheritChildren.isNotEmpty())
            overPartitions("DELETE", t.inheritanceTree().map { x -> planDelete0(inheritedTarget(st, t, x), a) })
        else if (t.partitionKey == null || t.leaves().isEmpty()) planDelete0(st, a)
        else overPartitions("DELETE", t.leaves().map { leaf -> planDelete0(st.copy(table = TableRef(QName(leaf.schema, leaf.name), st.table.alias ?: t.name)), a, t) })
    }

    /** RETURNING of a statement that reaches a table below [parent]: `*` is the parent's columns, whatever the child adds. */
    private fun parentColumns(returning: List<SelectItem>, parent: Table, child: Table): List<SelectItem> {
        if (child === parent) return returning
        return returning.flatMap { item ->
            if (item is SelectItem.Star && item.qualifier == null) {
                parent.columns.map { SelectItem.Item(Expr.ColumnRef(null, it.name), null) }
            } else {
                listOf(item)
            }
        }
    }

    /** The name the statement used for the parent still names the rows read from [child], a table below it. */
    private fun inheritedRef(ref: TableRef, parent: Table, child: Table) =
        TableRef(QName(child.schema, child.name), ref.alias ?: parent.name, only = true)

    /** The same UPDATE aimed at [child], a table below [parent]. */
    private fun inheritedTarget(st: S.Update, parent: Table, child: Table) =
        st.copy(table = inheritedRef(st.table, parent, child), returning = parentColumns(st.returning, parent, child))

    /** The same DELETE aimed at [child], a table below [parent]. */
    private fun inheritedTarget(st: S.Delete, parent: Table, child: Table) =
        st.copy(table = inheritedRef(st.table, parent, child), returning = parentColumns(st.returning, parent, child))

    /** One statement against a partitioned table runs as one plan per leaf partition; the counts add up and RETURNING rows are concatenated. */
    private fun overPartitions(verb: String, plans: List<DmlPlan>): DmlPlan = DmlPlan(plans.first().columns) { ctx ->
        val results = plans.map { it.run(ctx) }
        val rows = results.flatMap { (it as? Result.Rows)?.rows ?: emptyList() }
        val total = results.sumOf { (it as? Result.Command)?.count ?: (it as Result.Rows).rows.size.toLong() }
        resultFor("$verb $total", total, plans.first().columns, rows)
    }

    // ---- views with INSTEAD OF triggers ---------------------------------------------------------------------------------------------

    private fun viewScope(v: View, alias: String?) = Scope(v.columns.mapIndexed { i, c -> ScopeColumn(alias ?: v.name, c.name, c.type, i) })

    private fun insteadInsert(v: View, st: S.Insert, a: Analyzer): DmlPlan {
        enableSubqueries(a)
        val targets = st.columns?.map { n -> v.columns.indexOfFirst { it.name == n }.also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" of relation \"${v.name}\" does not exist") } } ?: v.columns.indices.toList()
        val (retCols, retExprs) = Queries.expandItems(st.returning, viewScope(v, null), a).let { t -> if (st.returning.isEmpty()) null to emptyList() else t.map { ColumnInfo(it.first, it.second.type) } to t.map { it.second } }
        val sourceRows: List<List<Bound?>>
        var queryPlan: Queries.QueryPlan? = null
        when {
            st.rows != null -> sourceRows = st.rows!!.map { r -> r.mapIndexed { i, e -> if (e === Expr.Default) null else a.coerce(a.bind(e, Scope.EMPTY), v.columns[targets[i]].type, assignment = true, deferDomainChecks = true, what = "column \"${v.columns[targets[i]].name}\"") } }
            st.query != null -> { sourceRows = emptyList(); queryPlan = Queries(s, this).planSelect(st.query!!, a) }
            else -> sourceRows = listOf(emptyList())
        }
        return DmlPlan(retCols) { ctx ->
            val out = ArrayList<Array<Any?>>(); var n = 0L
            fun fire(vals: Array<Any?>) { s.triggers.insteadRow(v, "INSERT", null, vals)?.let { r -> n++; if (retCols != null) out += Array(retExprs.size) { retExprs[it].eval(r, ctx) } } }
            if (queryPlan != null) for (r in queryPlan.run(ctx, s.snapshot())) fire(Array(v.columns.size) { c -> targets.indexOf(c).takeIf { it >= 0 && it < r.size }?.let { i -> r[i]?.let { x -> convertAssigned(x, queryPlan.columns[i].type, v.columns[c].type, ctx) } } })
            else for (r in sourceRows) fire(Array(v.columns.size) { c -> targets.indexOf(c).takeIf { it >= 0 && it < r.size }?.let { i -> r[i]?.eval(emptyArray(), ctx) } })
            resultFor("INSERT 0 $n", n, retCols, out)
        }
    }

    private fun insteadUpdate(v: View, st: S.Update, a: Analyzer): DmlPlan {
        enableSubqueries(a)
        if (st.from.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "UPDATE ... FROM on a view with INSTEAD OF triggers is not supported yet")
        val scope = viewScope(v, st.table.alias)
        val filter = st.where?.let { a.boolean(a.bind(it, scope)) }
        val sets = st.set.map { asg -> val i = v.columns.indexOfFirst { it.name == asg.column }.also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${asg.column}\" of relation \"${v.name}\" does not exist") }
            i to (if (asg.value === Expr.Default) null else a.coerce(a.bind(asg.value, scope), v.columns[i].type, assignment = true, deferDomainChecks = true, what = "column \"${asg.column}\"")) }
        val (retCols, retExprs) = if (st.returning.isEmpty()) null to emptyList() else Queries.expandItems(st.returning, scope, a).let { t -> t.map { ColumnInfo(it.first, it.second.type) } to t.map { it.second } }
        return DmlPlan(retCols) { ctx ->
            val out = ArrayList<Array<Any?>>(); var n = 0L
            for (old in v.rows(s, s.snapshot()).filter { filter == null || filter.eval(it, ctx) == true }) {
                val new = old.copyOf(); for ((i, b) in sets) new[i] = b?.eval(old, ctx)
                s.triggers.insteadRow(v, "UPDATE", old, new)?.let { r -> n++; if (retCols != null) out += Array(retExprs.size) { retExprs[it].eval(r, ctx) } }
            }
            resultFor("UPDATE $n", n, retCols, out)
        }
    }

    private fun insteadDelete(v: View, st: S.Delete, a: Analyzer): DmlPlan {
        enableSubqueries(a)
        if (st.using.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "DELETE ... USING on a view with INSTEAD OF triggers is not supported yet")
        val scope = viewScope(v, st.table.alias)
        val filter = st.where?.let { a.boolean(a.bind(it, scope)) }
        val (retCols, retExprs) = if (st.returning.isEmpty()) null to emptyList() else Queries.expandItems(st.returning, scope, a).let { t -> t.map { ColumnInfo(it.first, it.second.type) } to t.map { it.second } }
        return DmlPlan(retCols) { ctx ->
            val out = ArrayList<Array<Any?>>(); var n = 0L
            for (old in v.rows(s, s.snapshot()).filter { filter == null || filter.eval(it, ctx) == true }) {
                s.triggers.insteadRow(v, "DELETE", old, null)?.let { r -> n++; if (retCols != null) out += Array(retExprs.size) { retExprs[it].eval(r, ctx) } }
            }
            resultFor("DELETE $n", n, retCols, out)
        }
    }

    private fun noPartition(t: Table, vals: Array<Any?>): PgException {
        val key = t.partitionKey!!
        return PgException(SqlState.CHECK_VIOLATION, "no partition of relation \"${t.name}\" found for row")
            .withDetail("Partition key of the failing row contains (${key.columns.joinToString(", ") { t.columns[it].name }}) = (${key.columns.joinToString(", ") { vals[it]?.let { v -> t.columns[it].type.format(v, s.session) } ?: "null" }}).")
            .also { it.schema = t.schema; it.table = t.name }
    }

    private fun notMatview(t: Table): Table { if (t.foreignServer != null) s.foreignTables.noHandler(t); if (t.matviewQuery != null) throw PgException("42809", "cannot change materialized view \"${t.name}\""); return t }

    private fun planInsert0(st: S.Insert, a: Analyzer): DmlPlan {
        enableSubqueries(a)
        val t = notMatview(dmlTable(st.table))
        s.enforce.requireWrite(t, 'a', st.columns ?: t.columns.filter { it.generated == null && it.identity != com.sunbeamforce.lethe.sql.Statement.IdentityKind.ALWAYS }.map { it.name })
        s.enforce.requireReadColumns(t, s.enforce.columnsMentioned(t, st.returning, st.onConflict?.where))
        st.onConflict?.takeIf { !it.doNothing }?.let { oc -> s.enforce.requireWrite(t, 'w', oc.set.map { it.column }); s.enforce.requireReadColumns(t, s.enforce.columnsMentioned(t, oc.set.map { it.value }, oc.where)) }
        val vtl = vt
        val checkBounds = vtl?.checks(a) ?: emptyList()
        val targets: List<Int> = if (st.columns == null && vtl != null) vtl.columns.map { c -> if (c.index < 0) throw PgException("0A000", "cannot insert into column \"${c.name}\" of view \"${vtl.viewName}\"").withDetail("View columns that are not columns of their base relation are not updatable.") else c.index } else st.columns?.map { n -> colIndex(t, n, "INSERT").also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" of relation \"${t.name}\" does not exist") } } ?: t.columns.indices.toList()
        val defaults: List<Bound?> = t.columns.map { c -> if (c.generated != null) null else c.effectiveDefault?.let { a.coerce(a.bind(it, Scope.EMPTY), c.type, assignment = true, deferDomainChecks = true) } }
        val checks = boundChecks(t, a)
        val gens = generatedColumns(t, a)
        val retOn = oldNew(t, nameScope(t, null), st.returningNames, st.returning)
        val (retCols, retExprs) = returning(st.returning, t, null, a, retOn)
        fun retRow(row: Array<Any?>, old: Array<Any?>?, new: Array<Any?>?) = if (retOn == null) row else retOn.row(row, old, new)
        // each source row: an expression per target column, or null for DEFAULT
        val sourceRows: List<List<Bound?>>
        var queryPlan: Queries.QueryPlan? = null
        when {
            st.rows != null -> sourceRows = st.rows!!.map { r ->
                if (r.size > targets.size) throw PgException(SqlState.SYNTAX_ERROR, "INSERT has more expressions than target columns")
                if (r.size < targets.size && st.columns != null) throw PgException(SqlState.SYNTAX_ERROR, "INSERT has more target columns than expressions")
                r.mapIndexed { i, e -> if (e === Expr.Default) null else a.coerce(a.bind(e, Scope.EMPTY), t.columns[targets[i]].type, assignment = true, deferDomainChecks = true, what = "column \"${t.columns[targets[i]].name}\"") }
            }
            st.query != null -> { sourceRows = emptyList(); queryPlan = Queries(s, this).planSelect(st.query!!, a) }
            else -> sourceRows = listOf(emptyList())
        }
        for (row in sourceRows) for ((j, b) in row.withIndex()) if (b != null) {
            if (t.columns[targets[j]].identity == S.IdentityKind.ALWAYS) identityAlways(t, targets[j])
            if (t.columns[targets[j]].generated != null) generatedExplicit(t, targets[j])
        }
        if (queryPlan != null) for (i in targets) { if (t.columns[i].identity == S.IdentityKind.ALWAYS) identityAlways(t, i); if (t.columns[i].generated != null) generatedExplicit(t, i) }
        if (queryPlan != null) targets.forEachIndexed { k, ci ->
            val col = queryPlan.columns.getOrNull(k) ?: return@forEachIndexed
            val to = t.columns[ci].type
            // a column of known type must be assignable; an untyped literal is parsed as the target type
            if (!col.untyped && col.type !== UnknownType && to is RangeType && col.type !== to && !TypeSupport.assignable(col.type, to))
                throw PgException(SqlState.DATATYPE_MISMATCH, "column \"${t.columns[ci].name}\" is of type ${TypeSupport.display(to)} but expression is of type ${TypeSupport.display(col.type)}").also { it.hint = "You will need to rewrite or cast the expression." }
        }
        val own = joinedScope(t, t.name, null)
        val rlsInsert = s.rls.bound(t, "INSERT", true, a, own)
        val rlsReturn = if (st.returning.isEmpty()) null else s.rls.bound(t, "SELECT", false, a, own)
        val conflict = st.onConflict?.let { planConflict(t, it, a) }?.also { c ->
            if (!c.doNothing) s.publications.requireReplicaIdentity(t, true)
            if (!c.doNothing) { c.rlsUsing = conj(s.rls.bound(t, "UPDATE", false, a, own), s.rls.bound(t, "SELECT", false, a, own)); c.rlsCheck = s.rls.bound(t, "UPDATE", true, a, own); c.rlsReturn = rlsReturn }
        }
        val leafChecks = HashMap<Table, List<Pair<CheckConstraint, Bound>>>(); val leafConflicts = HashMap<Table, Conflict?>()
        fun checksFor(target: Table) = if (target === t) checks else leafChecks.getOrPut(target) { boundChecks(target, a) }
        fun conflictFor(target: Table): Conflict? = if (target === t) conflict else leafConflicts.getOrPut(target) { st.onConflict?.let { planConflict(target, it, a) } }
        return DmlPlan(retCols) { ctx -> s.triggers.withStatement(t, "INSERT") {
            val out = ArrayList<Array<Any?>>(); var n = 0L
            fun store(vals0: Array<Any?>) {
                var vals = s.triggers.beforeInsert(t, vals0) ?: return          // a BEFORE trigger may change the row or skip it
                applyGenerated(vals, gens, ctx)
                if (rlsInsert != null && rlsInsert.eval(vals, ctx) != true) throw s.rls.violation(t)
                val target = if (t.partitionKey != null) Partitions.route(t, vals) ?: throw noPartition(t, vals) else t          // a partitioned table hands the row to its partition
                if (target !== t) vals = s.triggers.beforeInsert(target, vals) ?: return
                val cf = conflictFor(target)
                if (cf != null) {
                    val hit = cf.find(vals, ctx)
                    if (hit == null && cf.doNothing && cf.noTarget && exclusionConflictExists(target, vals, ctx)) return
                    if (hit != null) {
                        if (cf.doNothing) return
                        val nv = cf.update(hit, vals, ctx, checksFor(target), gens) ?: return
                        n++; if (retCols != null) { val rr = retRow(nv, hit.values, nv); out += Array(retExprs.size) { retExprs[it].eval(rr, ctx) } }
                        return
                    }
                }
                insertRow(target, vals, ctx, checksFor(target)); s.triggers.afterInsert(target, vals); n++
                if (rlsReturn != null && rlsReturn.eval(vals, ctx) != true) throw s.rls.violation(t)
                if (vtl != null) for (cb in checkBounds) if (cb.eval(vals, ctx) != true) throw checkOptionFailed(vtl, t, vals)          // the check option is verified once the row is stored, as PostgreSQL does
 if (retCols != null) { val rr = retRow(vals, null, vals); out += Array(retExprs.size) { retExprs[it].eval(rr, ctx) } }
            }
            if (queryPlan != null) {
                for (r in queryPlan.run(ctx, s.snapshot())) {
                    val vals = arrayOfNulls<Any?>(t.columns.size); val given = BooleanArray(t.columns.size)
                    targets.forEachIndexed { i, ci -> if (i < r.size) { vals[ci] = r[i]?.let { v -> convertAssigned(v, queryPlan.columns[i].type, t.columns[ci].type, ctx) }; given[ci] = true } }
                    for (i in t.columns.indices) if (!given[i]) vals[i] = defaults[i]?.eval(emptyArray(), ctx)
                    store(vals)
                }
            } else for (r in sourceRows) {
                val vals = arrayOfNulls<Any?>(t.columns.size); val given = BooleanArray(t.columns.size)
                r.forEachIndexed { i, b -> if (b != null) { vals[targets[i]] = b.eval(emptyArray(), ctx); given[targets[i]] = true } }
                for (i in t.columns.indices) if (!given[i]) vals[i] = defaults[i]?.eval(emptyArray(), ctx)
                store(vals)
            }
            resultFor("INSERT 0 $n", n, retCols, out)
        } }
    }

    /** ON CONFLICT handling bound against the target table: finds the conflicting live row and applies DO UPDATE. */
    private inner class Conflict(val t: Table, val arbiters: List<UniqueConstraint>, val doNothing: Boolean, val sets: List<Pair<Int, Bound>>, val where: Bound?, val noTarget: Boolean = false) {
        /** Row level security for DO UPDATE: the existing row must pass the policies, the new row the UPDATE check (and the SELECT policy for RETURNING). */
        var rlsUsing: Bound? = null; var rlsCheck: Bound? = null; var rlsReturn: Bound? = null
        fun find(vals: Array<Any?>, ctx: EvalContext): RowVersion? {
            for (c in arbiters) {
                val key = uniqueKey(t, c, vals, ctx) ?: continue
                val hit = c.index[key]?.let { l -> synchronized(l) { l.toList() } }?.firstOrNull { alive(it) }
                if (hit != null) return hit
            }
            return null
        }

        /** Updates [hit] from the proposed row [excluded]; returns the new row, or null if the WHERE of DO UPDATE excluded it. */
        fun update(hit: RowVersion, excluded: Array<Any?>, ctx: EvalContext, checks: List<Pair<CheckConstraint, Bound>>, gens: List<Pair<Int, Bound>>): Array<Any?>? {
            if (rlsUsing != null && rlsUsing!!.eval(hit.values, ctx) != true) throw s.rls.violation(t, usingExpression = true)
            if (where != null && where.eval(cat(hit.values, excluded), ctx) != true) return null
            val old = claim(t, hit) { r -> where == null || where.eval(cat(r, excluded), ctx) == true } ?: return null
            val nv = old.values.copyOf()
            for ((i, b) in sets) nv[i] = b.eval(cat(old.values, excluded), ctx)
            applyGenerated(nv, gens, ctx)
            if (rlsCheck != null && rlsCheck!!.eval(nv, ctx) != true) throw s.rls.violation(t)
            if (rlsReturn != null && rlsReturn!!.eval(nv, ctx) != true) throw s.rls.violation(t)
            old.next = insertRow(t, nv, ctx, checks, replacing = old)
            referencedKeyChanged(t, old.values, nv, ctx)
            return nv
        }
    }

    private fun planConflict(t: Table, oc: S.OnConflict, a: Analyzer): Conflict {
        val arbiters = if (oc.target == null) {
            if (!oc.doNothing) throw PgException(SqlState.SYNTAX_ERROR, "ON CONFLICT DO UPDATE requires inference specification or constraint name").also { it.hint = "For example, ON CONFLICT (column_name)." }
            t.constraints.toList()
        } else {
            val cols = oc.target!!.map { n -> t.columnIndex(n).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" does not exist") } }
            t.constraints.filter { it.columns.isNotEmpty() && it.columns.toSet() == cols.toSet() && it.where == null }.also { if (it.isEmpty()) throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "there is no unique or exclusion constraint matching the ON CONFLICT specification") }
        }
        if (oc.doNothing) return Conflict(t, arbiters, true, emptyList(), null, noTarget = oc.target == null)
        // DO UPDATE sees the existing row as the table and the proposed row as `excluded`
        val n = t.columns.size
        val scope = Scope(t.columns.mapIndexed { i, c -> ScopeColumn(t.name, c.name, c.type, i) } + t.columns.mapIndexed { i, c -> ScopeColumn("excluded", c.name, c.type, n + i) })
        val sets = oc.set.map { asg ->
            val i = t.columnIndex(asg.column).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${asg.column}\" of relation \"${t.name}\" does not exist") }
            if (t.columns[i].generated != null && asg.value !== Expr.Default) throw PgException(SqlState.GENERATED_ALWAYS, "column \"${asg.column}\" can only be updated to DEFAULT").withDetail("Column \"${asg.column}\" is a generated column.")
            i to a.coerce(a.bind(asg.value, scope), t.columns[i].type, assignment = true, deferDomainChecks = true, what = "column \"${asg.column}\"")
        }
        return Conflict(t, arbiters, false, sets, oc.where?.let { a.boolean(a.bind(it, scope)) })
    }

    private fun identityAlways(t: Table, col: Int): Nothing =
        throw PgException(SqlState.GENERATED_ALWAYS, "cannot insert a non-DEFAULT value into column \"${t.columns[col].name}\"").withDetail("Column \"${t.columns[col].name}\" is an identity column defined as GENERATED ALWAYS.").also { it.hint = "Use OVERRIDING SYSTEM VALUE to override." }

    /** Target-table scope followed by the FROM/USING items' scope (their columns shifted past the target's). */
    private fun joinedScope(t: Table, alias: String?, extra: Queries.FromPlan?): Scope {
        val base = nameScope(t, alias).columns
        return if (extra == null) Scope(base) else Scope(base + extra.scope.columns.map { ScopeColumn(it.qualifier, it.name, it.type, it.index + base.size, it.hidden) })
    }

    private fun planUpdate0(st: S.Update, a: Analyzer, root: Table? = null, moved: MutableSet<RowVersion>? = null): DmlPlan {
        enableSubqueries(a)
        val t = notMatview(dmlTable(st.table.name))
        s.enforce.requireWrite(t, 'w', st.set.map { it.column })
        s.publications.requireReplicaIdentity(t, true)
        s.enforce.requireReadColumns(t, s.enforce.columnsMentioned(t, st.where, st.returning, st.set.map { it.value }, st.from))
        val from = if (st.from.isEmpty()) null else Queries(s, this).planFromList(st.from, a)
        val scope = joinedScope(t, st.table.alias, from)
        val sets = st.set.map { asg ->
            val i = colIndex(t, asg.column, "UPDATE").also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${asg.column}\" of relation \"${t.name}\" does not exist") }
            if (t.columns[i].identity == S.IdentityKind.ALWAYS && asg.value !== Expr.Default) throw PgException(SqlState.GENERATED_ALWAYS, "column \"${asg.column}\" can only be updated to DEFAULT").withDetail("Column \"${asg.column}\" is an identity column defined as GENERATED ALWAYS.")
            if (t.columns[i].generated != null && asg.value !== Expr.Default) throw PgException(SqlState.GENERATED_ALWAYS, "column \"${asg.column}\" can only be updated to DEFAULT").withDetail("Column \"${asg.column}\" is a generated column.")
            val b = if (asg.value === Expr.Default) (t.columns[i].effectiveDefault?.let { d -> a.coerce(a.bind(d, Scope.EMPTY), t.columns[i].type, assignment = true, deferDomainChecks = true) } ?: BConst(null, t.columns[i].type))
                    else if (asg.path.isNotEmpty()) Rows.assignInto(a, scope, a.bind(Expr.ColumnRef(st.table.alias ?: t.name, asg.column), scope), asg.path, asg.value, asg.column)
                    else a.coerce(a.bind(asg.value, scope), t.columns[i].type, assignment = true, deferDomainChecks = true, what = "column \"${asg.column}\"")
            i to b
        }
        val vtl = vt; val checkBounds = vtl?.checks(a) ?: emptyList()
        val own = joinedScope(t, t.name, null)          // policies name the table's columns with the table's own name
        val rlsT = root ?: t          // a partition is read and written under the policies of the partitioned table that was named
        val reads = s.enforce.columnsMentioned(t, st.where, st.returning, st.set.map { it.value }, st.from).isNotEmpty()
        val rlsUsing = conj(s.rls.bound(rlsT, "UPDATE", false, a, own), if (reads) s.rls.bound(rlsT, "SELECT", false, a, own) else null)
        val rlsCheck = s.rls.bound(rlsT, "UPDATE", true, a, own)
        val rlsReturn = if (st.returning.isEmpty()) null else s.rls.bound(rlsT, "SELECT", false, a, own)
        val filter = conj(conj(st.where?.let { a.boolean(a.bind(it, scope)) }, vtl?.whereBound(a)), rlsUsing)
        val probe = if (from == null) IndexProbe.plan(t, st.where, a, scope) else null
        val checks = boundChecks(t, a)
        val gens = generatedColumns(t, a)
        val width = t.columns.size
        val retOn = oldNew(t, scope, st.returningNames, st.returning)
        val retTargets = if (st.returning.isEmpty()) null else Queries.expandItems(st.returning, retOn?.scope ?: scope, a)
        val retCols = retTargets?.map { ColumnInfo(it.first, it.second.type) }
        val setColumns = sets.map { it.first }.toSet()
        return DmlPlan(retCols) { ctx -> s.triggers.withStatement(t, "UPDATE", setColumns) {
            val out = ArrayList<Array<Any?>>(); var n = 0L
            val fromRows: List<Array<Any?>> = if (from == null) listOf(emptyArray()) else from.rows(ctx, s.snapshot())
            val done = java.util.IdentityHashMap<RowVersion, Boolean>()
            for (cand in matching(t, null, ctx, probe)) {
                var hit: Array<Any?>? = null
                for (fr in fromRows) { val combined = cat(cand.values, fr); if (filter == null || filter.eval(combined, ctx) == true) { hit = fr; break } }   // a target row joins at most once
                if (hit == null) continue
                if (moved != null && cand in moved) continue
                val fr = hit
                fun compute(base: RowVersion): Array<Any?> { val vals = base.values.copyOf(); val src = cat(base.values, fr); for ((i, b) in sets) vals[i] = b.eval(src, ctx); applyGenerated(vals, gens, ctx); return vals }
                var vals = compute(cand)
                if (t.triggers.isNotEmpty()) vals = s.triggers.beforeUpdate(t, cand.values, vals, setColumns) ?: continue          // a BEFORE trigger may change the new row or skip the update
                val old = claim(t, cand, updateMode(t, cand.values, vals)) { r -> filter == null || filter.eval(cat(r, fr), ctx) == true } ?: continue
                if (done.put(old, true) != null) continue
                if (old !== cand) vals = compute(old)
                if (rlsCheck != null && rlsCheck.eval(vals, ctx) != true) throw s.rls.violation(t)
                if (rlsReturn != null && rlsReturn.eval(vals, ctx) != true) throw s.rls.violation(t)
                if (root != null) {
                    val dest = Partitions.route(root, vals) ?: throw noPartition(root, vals)
                    if (dest !== t) {          // the new key belongs to another partition: the row is deleted here and inserted there
                        moved?.add(insertRow(dest, vals, ctx, boundChecks(dest, a))); n++
                        if (retTargets != null) { val rr = cat(vals, fr).let { r -> retOn?.row(r, old.values, vals) ?: r }; out += Array(retTargets.size) { retTargets[it].second.eval(rr, ctx) } }
                        continue
                    }
                }
                val nv = insertRow(t, vals, ctx, checks, replacing = old)
                old.next = nv
                if (vtl != null) for (cb in checkBounds) if (cb.eval(vals, ctx) != true) throw checkOptionFailed(vtl, t, vals)
                referencedKeyChanged(t, old.values, vals, ctx)
                s.triggers.afterUpdate(t, old.values, vals, setColumns)
                n++
                if (retTargets != null) { val rr = cat(vals, fr).let { r -> retOn?.row(r, old.values, vals) ?: r }; out += Array(retTargets.size) { retTargets[it].second.eval(rr, ctx) } }
            }
            resultFor("UPDATE $n", n, retCols, out)
        } }
    }

    private fun planDelete0(st: S.Delete, a: Analyzer, root: Table? = null): DmlPlan {
        enableSubqueries(a)
        val t = notMatview(dmlTable(st.table.name))
        s.enforce.requireWrite(t, 'd')
        s.publications.requireReplicaIdentity(t, false)
        s.enforce.requireReadColumns(t, s.enforce.columnsMentioned(t, st.where, st.returning, st.using))
        val using = if (st.using.isEmpty()) null else Queries(s, this).planFromList(st.using, a)
        val scope = joinedScope(t, st.table.alias, using)
        val own = joinedScope(t, t.name, null)
        val reads = s.enforce.columnsMentioned(t, st.where, st.returning, st.using).isNotEmpty()
        val rlsT = root ?: t
        val rlsUsing = conj(s.rls.bound(rlsT, "DELETE", false, a, own), if (reads) s.rls.bound(rlsT, "SELECT", false, a, own) else null)
        val filter = conj(conj(st.where?.let { a.boolean(a.bind(it, scope)) }, vt?.whereBound(a)), rlsUsing)
        val probe = if (using == null) IndexProbe.plan(t, st.where, a, scope) else null
        val retOn = oldNew(t, scope, st.returningNames, st.returning)
        val retTargets = if (st.returning.isEmpty()) null else Queries.expandItems(st.returning, retOn?.scope ?: scope, a)
        val retCols = retTargets?.map { ColumnInfo(it.first, it.second.type) }
        return DmlPlan(retCols) { ctx -> s.triggers.withStatement(t, "DELETE") {
            val out = ArrayList<Array<Any?>>(); var n = 0L
            val usingRows: List<Array<Any?>> = if (using == null) listOf(emptyArray()) else using.rows(ctx, s.snapshot())
            for (cand in matching(t, null, ctx, probe)) {
                var hit: Array<Any?>? = null
                for (ur in usingRows) if (filter == null || filter.eval(cat(cand.values, ur), ctx) == true) { hit = ur; break }
                if (hit == null) continue
                val ur = hit
                if (t.triggers.isNotEmpty() && !s.triggers.beforeDelete(t, cand.values)) continue          // a BEFORE trigger skipped the delete
                val old = claim(t, cand) { r -> filter == null || filter.eval(cat(r, ur), ctx) == true } ?: continue
                deleteEffects(t, old.values, ctx)
                s.triggers.afterDelete(t, old.values)
                n++
                if (retTargets != null) { val rr = cat(old.values, ur).let { r -> retOn?.row(r, old.values, null) ?: r }; out += Array(retTargets.size) { retTargets[it].second.eval(rr, ctx) } }
            }
            resultFor("DELETE $n", n, retCols, out)
        } }
    }

    // ---- MERGE -----------------------------------------------------------------------------------------------------------------------

    private class MergeAct(val clause: S.MergeClause, val cond: Bound?, val sets: List<Pair<Int, Bound>> = emptyList(), val targets: List<Int> = emptyList(), val values: List<Bound?> = emptyList())

    /**
     * `MERGE INTO target USING source ON cond WHEN [NOT] MATCHED ...`: every source row is joined with the target rows as they were when the statement
     * began; a matching pair runs the first `WHEN MATCHED` clause whose condition holds, a source row without a partner the first `WHEN NOT MATCHED` one.
     * A target row changed or deleted twice is an error (21000). The tag is `MERGE n`, n counting the rows inserted, updated and deleted.
     */
    fun planMerge(st: S.Merge, a: Analyzer): DmlPlan = withCtes(st.with, st.withRecursive, a) {
        enableSubqueries(a)
        val rel = dmlRelation(st.table.name)
        if (rel is View) throw PgException("0A000", "cannot execute MERGE on relation \"${rel.name}\"").withDetail("This operation is not supported for views.")
        val t = dmlTable(st.table.name)
        if (t.foreignServer != null) s.foreignTables.refuse(t, "execute MERGE on", "0A000")
        if (st.clauses.any { it.kind == "UPDATE" }) s.publications.requireReplicaIdentity(t, true)
        if (st.clauses.any { it.kind == "DELETE" }) s.publications.requireReplicaIdentity(t, false)
        if (t.matviewQuery != null) throw PgException("0A000", "cannot execute MERGE on relation \"${t.name}\"").withDetail("This operation is not supported for materialized views.")
        for (matched in listOf(true, false)) { val g = st.clauses.filter { it.matched == matched }; val i = g.indexOfFirst { it.condition == null }; if (i >= 0 && i < g.size - 1) throw PgException(SqlState.SYNTAX_ERROR, "unreachable WHEN clause specified after unconditional WHEN clause") }
        val kinds = st.clauses.map { it.kind }.toSet()
        val updateCols = st.clauses.filter { it.kind == "UPDATE" }.flatMap { c -> c.set.map { it.column } }
        if ("UPDATE" in kinds) s.enforce.requireWrite(t, 'w', updateCols)
        if ("DELETE" in kinds) s.enforce.requireWrite(t, 'd')
        if ("INSERT" in kinds) s.enforce.requireWrite(t, 'a', st.clauses.filter { it.kind == "INSERT" }.flatMap { c -> c.columns ?: t.columns.filter { it.generated == null && it.identity != S.IdentityKind.ALWAYS }.map { it.name } })
        s.enforce.requireReadColumns(t, s.enforce.columnsMentioned(t, st.on, st.clauses.map { it.condition }, st.clauses.flatMap { c -> c.set.map { it.value } }, st.returning))
        val from = Queries(s, this).planFromList(listOf(st.source), a)!!
        val width = t.columns.size
        val scope = joinedScope(t, st.table.alias, from)
        val srcOnly = Scope(from.scope.columns.map { ScopeColumn(it.qualifier, it.name, it.type, it.index + width, it.hidden) })          // WHEN NOT MATCHED cannot name the target
        val on = a.boolean(a.bind(st.on, scope))
        val defaults: List<Bound?> = t.columns.map { c -> if (c.generated != null) null else c.effectiveDefault?.let { a.coerce(a.bind(it, Scope.EMPTY), c.type, assignment = true, deferDomainChecks = true) } }
        val action = arrayOfNulls<String>(1)          // what merge_action() reports while RETURNING is evaluated: INSERT, UPDATE or DELETE
        a.mergeAction = action
        // `RETURNING *` of a MERGE lists the source's columns first, then the target's
        val retScope = Scope(scope.columns.filter { it.index >= width } + scope.columns.filter { it.index < width })
        val retOn = oldNew(t, retScope, st.returningNames, st.returning)
        val retTargets = if (st.returning.isEmpty()) null else Queries.expandItems(st.returning, retOn?.scope ?: retScope, a)
        a.mergeAction = null
        val retCols = retTargets?.map { ColumnInfo(it.first, it.second.type) }
        val acts = st.clauses.map { c ->
            val cond = c.condition?.let { a.boolean(a.bind(it, if (c.matched) scope else srcOnly)) }
            when (c.kind) {
                "UPDATE" -> MergeAct(c, cond, c.set.map { asg ->
                    val i = colIndex(t, asg.column, "UPDATE").also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${asg.column}\" of relation \"${t.name}\" does not exist") }
                    if (t.columns[i].identity == S.IdentityKind.ALWAYS && asg.value !== Expr.Default) throw PgException(SqlState.GENERATED_ALWAYS, "column \"${asg.column}\" can only be updated to DEFAULT")
                    if (t.columns[i].generated != null && asg.value !== Expr.Default) throw PgException(SqlState.GENERATED_ALWAYS, "column \"${asg.column}\" can only be updated to DEFAULT")
                    i to (if (asg.value === Expr.Default) (t.columns[i].effectiveDefault?.let { d -> a.coerce(a.bind(d, Scope.EMPTY), t.columns[i].type, assignment = true, deferDomainChecks = true) } ?: BConst(null, t.columns[i].type))
                          else a.coerce(a.bind(asg.value, scope), t.columns[i].type, assignment = true, deferDomainChecks = true, what = "column \"${asg.column}\""))
                })
                "INSERT" -> {
                    if (c.overriding != null) throw PgException("0A000", "OVERRIDING in MERGE is not supported yet")
                    val targets = c.columns?.map { n -> colIndex(t, n, "INSERT").also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" of relation \"${t.name}\" does not exist") } } ?: t.columns.indices.toList()
                    val vals = c.values ?: emptyList()
                    if (c.values != null && vals.size > targets.size) throw PgException(SqlState.SYNTAX_ERROR, "INSERT has more expressions than target columns")
                    if (c.values != null && vals.size < targets.size && c.columns != null) throw PgException(SqlState.SYNTAX_ERROR, "INSERT has more target columns than expressions")
                    val bound = vals.mapIndexed { i, e -> if (e === Expr.Default) null else a.coerce(a.bind(e, srcOnly), t.columns[targets[i]].type, assignment = true, deferDomainChecks = true, what = "column \"${t.columns[targets[i]].name}\"") }
                    for ((j, b) in bound.withIndex()) if (b != null) { if (t.columns[targets[j]].identity == S.IdentityKind.ALWAYS) identityAlways(t, targets[j]); if (t.columns[targets[j]].generated != null) generatedExplicit(t, targets[j]) }
                    MergeAct(c, cond, targets = targets.take(bound.size), values = bound)
                }
                else -> MergeAct(c, cond)
            }
        }
        val matchedActs = acts.filter { it.clause.matched }; val unmatchedActs = acts.filter { !it.clause.matched }
        val own = joinedScope(t, t.name, null)
        val rlsSel = s.rls.bound(t, "SELECT", false, a, own)          // target rows the SELECT policy hides are not there for the join
        val rlsUpdUsing = if ("UPDATE" in kinds) s.rls.bound(t, "UPDATE", false, a, own) else null
        val rlsUpdCheck = if ("UPDATE" in kinds) s.rls.bound(t, "UPDATE", true, a, own) else null
        val rlsDelUsing = if ("DELETE" in kinds) s.rls.bound(t, "DELETE", false, a, own) else null
        val rlsInsert = if ("INSERT" in kinds) s.rls.bound(t, "INSERT", true, a, own) else null
        val checkCache = HashMap<Table, List<Pair<CheckConstraint, Bound>>>()
        fun checksFor(x: Table) = checkCache.getOrPut(x) { boundChecks(x, a) }
        val gens = generatedColumns(t, a)
        val leaves = if (t.partitionKey != null) t.leaves() else listOf(t)
        val setColumns = acts.filter { it.clause.kind == "UPDATE" }.flatMap { m -> m.sets.map { it.first } }.toSet()
        fun twice(): PgException = PgException("21000", "MERGE command cannot affect row a second time").also { it.hint = "Ensure that not more than one source row matches any one target row." }
        val body: (EvalContext) -> Result = { ctx ->
            var n = 0L
            val out = ArrayList<Array<Any?>>()
            fun emit(kind: String, row: Array<Any?>, src: Array<Any?>, old: Array<Any?>? = null) {
                if (retTargets == null) return
                action[0] = kind
                val joinedRow = cat(row, src).let { r -> retOn?.row(r, if (kind == "INSERT") null else old ?: row, if (kind == "DELETE") null else row) ?: r }
                out += Array(retTargets.size) { retTargets[it].second.eval(joinedRow, ctx) }
            }
            val srcRows = from.rows(ctx, s.snapshot())
            val targetRows = ArrayList<Pair<Table, RowVersion>>().also { l -> for (leaf in leaves) for (rv in matching(leaf, null, ctx, null)) if (rlsSel == null || rlsSel.eval(rv.values, ctx) == true) l += leaf to rv }
            val touched = java.util.IdentityHashMap<RowVersion, Boolean>()
            val noTarget = arrayOfNulls<Any?>(width)
            for (sr in srcRows) {
                var matchedAny = false
                for ((leaf, cand) in targetRows) {
                    val joined = cat(cand.values, sr)
                    if (on.eval(joined, ctx) != true) continue
                    matchedAny = true
                    fun pick(row: Array<Any?>): MergeAct? = matchedActs.firstOrNull { it.cond == null || it.cond.eval(row, ctx) == true }
                    fun compute(act: MergeAct, base: RowVersion): Array<Any?> { val vals = base.values.copyOf(); val src = cat(base.values, sr); for ((i, b) in act.sets) vals[i] = b.eval(src, ctx); applyGenerated(vals, gens, ctx); return vals }
                    val act0 = pick(joined) ?: continue
                    if (act0.clause.kind == "NOTHING") continue
                    if (touched.containsKey(cand)) throw twice()
                    if (act0.clause.kind == "DELETE" && rlsDelUsing != null && rlsDelUsing.eval(cand.values, ctx) != true) throw s.rls.targetViolation(t)
                    if (act0.clause.kind == "UPDATE" && rlsUpdUsing != null && rlsUpdUsing.eval(cand.values, ctx) != true) throw s.rls.targetViolation(t)
                    // lock the row; if another transaction changed it meanwhile the join and the WHEN conditions are judged again on the new version
                    val pre = if (act0.clause.kind == "UPDATE") compute(act0, cand) else null          // computed once: a default such as nextval() must not be drawn twice
                    val mode = if (pre != null) updateMode(leaf, cand.values, pre) else LockMode.UPDATE
                    val old = claim(leaf, cand, mode) { r -> on.eval(cat(r, sr), ctx) == true } ?: run { matchedAny = false; null } ?: continue
                    val act = if (old === cand) act0 else (pick(cat(old.values, sr)) ?: continue)
                    when (act.clause.kind) {
                        "NOTHING" -> {}
                        "DELETE" -> {
                            if (leaf.triggers.isNotEmpty() && !s.triggers.beforeDelete(leaf, old.values)) continue
                            touched[cand] = true
                            deleteEffects(leaf, old.values, ctx); s.triggers.afterDelete(leaf, old.values); n++
                            emit("DELETE", old.values, sr)
                        }
                        "UPDATE" -> {
                            var vals = if (pre != null && old === cand && act === act0) pre else compute(act, old)
                            if (leaf.triggers.isNotEmpty()) vals = s.triggers.beforeUpdate(leaf, old.values, vals, setColumns) ?: continue
                            touched[cand] = true
                            if (rlsUpdCheck != null && rlsUpdCheck.eval(vals, ctx) != true) throw s.rls.violation(t)
                            if (t.partitionKey != null) {
                                val dest = Partitions.route(t, vals) ?: throw noPartition(t, vals)
                                if (dest !== leaf) { insertRow(dest, vals, ctx, checksFor(dest)); n++; emit("UPDATE", vals, sr, old.values); continue }
                            }
                            val nv = insertRow(leaf, vals, ctx, checksFor(leaf), replacing = old)
                            old.next = nv
                            referencedKeyChanged(leaf, old.values, vals, ctx)
                            s.triggers.afterUpdate(leaf, old.values, vals, setColumns)
                            n++
                            emit("UPDATE", nv.values, sr, old.values)
                        }
                    }
                }
                if (!matchedAny) {
                    val joined = cat(noTarget, sr)
                    val act = unmatchedActs.firstOrNull { it.cond == null || it.cond.eval(joined, ctx) == true } ?: continue
                    if (act.clause.kind != "INSERT") continue
                    val vals = arrayOfNulls<Any?>(width); val given = BooleanArray(width)
                    act.values.forEachIndexed { i, b -> if (b != null) { vals[act.targets[i]] = b.eval(joined, ctx); given[act.targets[i]] = true } }
                    for (i in 0 until width) if (!given[i]) vals[i] = defaults[i]?.eval(emptyArray(), ctx)
                    var row = s.triggers.beforeInsert(t, vals) ?: continue
                    applyGenerated(row, gens, ctx)
                    if (rlsInsert != null && rlsInsert.eval(row, ctx) != true) throw s.rls.violation(t)
                    val dest = if (t.partitionKey != null) Partitions.route(t, row) ?: throw noPartition(t, row) else t
                    if (dest !== t) row = s.triggers.beforeInsert(dest, row) ?: continue
                    insertRow(dest, row, ctx, checksFor(dest)); s.triggers.afterInsert(dest, row); n++
                    emit("INSERT", row, sr)
                }
            }
            resultFor("MERGE $n", n, retCols, out)
        }
        DmlPlan(retCols) { ctx ->
            var run: () -> Result = { body(ctx) }
            for (op in listOf("DELETE", "UPDATE", "INSERT")) if (op in kinds) { val inner = run; run = { s.triggers.withStatement(t, op, if (op == "UPDATE") setColumns else null) { inner() } } }
            run()
        }
    }

    // ---- row-level machinery ----------------------------------------------------------------------------------------------------------

    private fun fmt(t: Table, vals: Array<Any?>) = vals.mapIndexed { i, v -> v?.let { t.columns[i].type.format(it, s.session) } ?: "null" }.joinToString(", ")

    private fun checkNotNull(t: Table, vals: Array<Any?>) {
        for (i in t.columns.indices) if (t.columns[i].notNull && vals[i] == null)
            throw PgException(SqlState.NOT_NULL_VIOLATION, "null value in column \"${t.columns[i].name}\" of relation \"${t.name}\" violates not-null constraint").withDetail("Failing row contains (${fmt(t, vals)}).").onColumn(t.schema, t.name, t.columns[i].name)
    }

    /** The index key of [vals] under [c] (SQL-value normalised), or null if the row is not indexed (a NULL key part, or outside a partial index's predicate). */
    fun uniqueKey(t: Table, c: UniqueConstraint, vals: Array<Any?>, ctx: EvalContext): List<Any?>? {
        if (c.keyExprs == null) return keyOf(c.columns, vals)
        val (keys, pred) = c.bound(t, s.session)
        if (pred != null && pred.eval(vals, ctx) != true) return null
        val k = keys.map { it.eval(vals, ctx) }
        return if (k.any { it == null }) null else k.map { TypeSupport.key(it) }
    }

    private fun keyOf(cols: List<Int>, vals: Array<Any?>): List<Any?>? {
        val k = cols.map { vals[it] }
        return if (k.any { it == null }) null else k.map { TypeSupport.key(it) }
    }

    /** Is [v] a live row from a writer's point of view (own and committed work count, aborted does not)? Waits for in-progress writers. */
    /** A row-changing statement names a table in a schema that does not exist: the server says the relation does not exist (42P01), not the schema. */
    private fun dmlRelation(n: QName): Relation = try { s.relationOf(n) } catch (e: PgException) { if (e.sqlState == SqlState.INVALID_SCHEMA_NAME) throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist") else throw e }
    private fun dmlTable(n: QName): Table = try { s.tableOf(n) } catch (e: PgException) { if (e.sqlState == SqlState.INVALID_SCHEMA_NAME) throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist") else throw e }

    fun alive(v: RowVersion): Boolean {
        while (true) {
            val xmin = v.xmin
            if (!own(xmin)) when (mgr.statusOf(xmin)) { TransactionManager.Status.ABORTED -> return false; TransactionManager.Status.ACTIVE -> { s.waitFor(xmin); continue }; else -> {} }
            val xmax = v.xmax
            if (xmax == 0L) return true
            if (own(xmax)) return false
            when (mgr.statusOf(xmax)) { TransactionManager.Status.ABORTED -> return true; TransactionManager.Status.COMMITTED -> return false; TransactionManager.Status.ACTIVE -> s.waitFor(xmax) }
        }
    }

    /** Is [v] live right now: own and committed work counts, aborted does not; null when a writer is still in progress and the answer depends on it (no waiting here). */
    private fun aliveNow(v: RowVersion): Boolean? {
        val xmin = v.xmin
        if (!own(xmin)) when (mgr.statusOf(xmin)) { TransactionManager.Status.ABORTED -> return false; TransactionManager.Status.ACTIVE -> return null; else -> {} }
        val xmax = v.xmax
        if (xmax == 0L) return true
        if (own(xmax)) return false
        return when (mgr.statusOf(xmax)) { TransactionManager.Status.ABORTED -> true; TransactionManager.Status.COMMITTED -> false; else -> null }
    }

    /** The second look at the unique keys, made while holding the table's unique lock: throws on a conflict, returns the in-progress versions to wait for (null when the keys are free). */
    private fun recheckUniques(t: Table, keys: List<List<Any?>?>, vals: Array<Any?>, replacing: RowVersion?, deferred: MutableList<Pair<UniqueConstraint, List<Any?>>>): List<RowVersion>? {
        var pending: ArrayList<RowVersion>? = null
        t.constraints.forEachIndexed { i, c ->
            val k = keys[i] ?: return@forEachIndexed
            val existing = c.index[k] ?: return@forEachIndexed
            for (e in synchronized(existing) { existing.toList() }) {
                if (e === replacing) continue
                when (aliveNow(e)) {
                    null -> (pending ?: ArrayList<RowVersion>().also { pending = it }) += e
                    true -> { if (s.isDeferred(c.name, c.deferrable, c.initiallyDeferred)) { if (deferred.none { it.first === c }) deferred += c to k } else throw uniqueViolation(t, c, vals, k); break }
                    false -> {}
                }
            }
        }
        return pending
    }

    fun insertRow(t: Table, vals: Array<Any?>, ctx: EvalContext, checks: List<Pair<CheckConstraint, Bound>>, replacing: RowVersion? = null): RowVersion {
        for (i in t.columns.indices) t.columns[i].domain?.let { d -> s.domains.validate(d, vals[i], ctx) }          // a domain's NOT NULL and CHECKs come before the table's own constraints
        checkNotNull(t, vals)
        if (t.partitionParent != null && !Partitions.satisfied(t, vals))
            throw PgException(SqlState.CHECK_VIOLATION, "new row for relation \"${t.name}\" violates partition constraint").withDetail("Failing row contains (${fmt(t, vals)}).").also { it.schema = t.schema; it.table = t.name }
        for ((c, b) in checks) if (b.eval(vals, ctx) == false)
            throw PgException(SqlState.CHECK_VIOLATION, "new row for relation \"${t.name}\" violates check constraint \"${c.name}\"").withDetail("Failing row contains (${fmt(t, vals)}).").onConstraint(t.schema, t.name, c.name)
        val deferredFks = ArrayList<ForeignKey>()
        for (fk in t.foreignKeys) if (replacing == null || fk.columns.any { replacing.values[it] != vals[it] }) {          // only a changed key needs the parent check
            if (s.isDeferred(fk.name, fk.deferrable, fk.initiallyDeferred)) deferredFks += fk else checkParentExists(fk, vals)
        }
        val keys = t.constraints.map { uniqueKey(t, it, vals, ctx) }
        val deferredUniques = ArrayList<Pair<UniqueConstraint, List<Any?>>>()
        t.constraints.forEachIndexed { i, c ->
            val k = keys[i] ?: return@forEachIndexed
            val existing = c.index[k] ?: return@forEachIndexed
            if (synchronized(existing) { existing.toList() }.any { it !== replacing && alive(it) }) {
                if (s.isDeferred(c.name, c.deferrable, c.initiallyDeferred)) { deferredUniques += c to k; return@forEachIndexed }
                throw uniqueViolation(t, c, vals, k)
            }
        }
        val exKeys = t.exclusions.map { exclusionKey(t, it, vals, ctx) }
        val deferredEx = ArrayList<ExclusionConstraint>()
        t.exclusions.forEachIndexed { i, c ->
            val k = exKeys[i] ?: return@forEachIndexed
            val candidates = c.index[k]?.let { l -> synchronized(l) { l.toList() } } ?: return@forEachIndexed
            for (old in candidates) {
                if (old === replacing || !alive(old) || !exclusionConflicts(t, c, vals, old.values, ctx)) continue
                if (s.isDeferred(c.name, c.deferrable, c.initiallyDeferred)) { deferredEx += c; break }
                throw exclusionViolation(t, c, vals, old.values, ctx, "conflicting key value violates exclusion constraint")
            }
        }
        val v = RowVersion(xid, vals)
        // claim the unique keys: the check and the entry of [v] into the key lists are one step under the table's unique lock; a writer still in progress is waited for outside it, then the check runs again
        while (true) {
            var mustWait: List<RowVersion>? = null
            synchronized(t.uniqueLock) {
                mustWait = recheckUniques(t, keys, vals, replacing, deferredUniques)
                if (mustWait == null) {
                db.noteWrite()
                if (replacing != null) v.lockers = replacing.lockers.filter { mgr.statusOf(it.xid) == TransactionManager.Status.ACTIVE }.toTypedArray()   // locks held on the old row keep protecting the new one
                t.data.append(v, replacing) { mgr to { xid -> db.sessions.values.all { it.seesForPruning(xid, it === s) } } }
                if (replacing == null) s.ssiWrite(t, null, v) else s.ssiWrite(t, replacing, v)
                t.addToPlainIndexes(v)
                t.constraints.forEachIndexed { i, c -> keys[i]?.let { k ->
                    // a concurrent vacuum may detach an emptied list from the map: add to the list only while it is still the map's
                    while (true) { val l = c.index.computeIfAbsent(k) { ArrayList() }; synchronized(l) { if (c.index[k] === l) { l += v; return@let } } }
                } }
                }
            }
            (mustWait ?: break).forEach { alive(it) }
        }
        t.exclusions.forEachIndexed { i, c -> exKeys[i]?.let { k ->
            while (true) { val l = c.index.computeIfAbsent(k) { ArrayList() }; synchronized(l) { if (c.index[k] === l) { l += v; return@let } } }
        } }
        for (fk in deferredFks) deferChild(fk, v)
        for ((c, k) in deferredUniques) deferUnique(t, c, k)
        for (c in deferredEx) deferExclusion(t, c, v)
        return v
    }

    // ---- exclusion constraints --------------------------------------------------------------------------------------------------------------

    /** The bucket of [vals] under [c]: the values of its `=` elements; null when the row is outside the constraint (its WHERE fails, or an `=` element is NULL). */
    internal fun exclusionKey(t: Table, c: ExclusionConstraint, vals: Array<Any?>, ctx: EvalContext): List<Any?>? {
        val b = c.bound(t, s.session)
        if (b.whereNew != null && b.whereNew.eval(vals, ctx) != true) return null
        val k = b.eqSlots.map { b.keys[it].eval(vals, ctx) }
        return if (k.any { it == null }) null else k.map { TypeSupport.key(it) }
    }

    /** Do the two rows violate [c] together: every element pair satisfies its operator. */
    internal fun exclusionConflicts(t: Table, c: ExclusionConstraint, a: Array<Any?>, b: Array<Any?>, ctx: EvalContext): Boolean {
        val bound = c.bound(t, s.session)
        val both = arrayOfNulls<Any?>(a.size + b.size); System.arraycopy(a, 0, both, 0, a.size); System.arraycopy(b, 0, both, a.size, b.size)
        return bound.conds.all { it.eval(both, ctx) == true }
    }

    private fun exclusionConflictExists(t: Table, vals: Array<Any?>, ctx: EvalContext): Boolean = t.exclusions.any { c ->
        val k = exclusionKey(t, c, vals, ctx) ?: return@any false
        c.index[k]?.let { l -> synchronized(l) { l.toList() } }?.any { alive(it) && exclusionConflicts(t, c, vals, it.values, ctx) } == true
    }

    private fun elementValues(t: Table, c: ExclusionConstraint, vals: Array<Any?>, ctx: EvalContext): String {
        val b = c.bound(t, s.session)
        return b.keys.joinToString(", ") { k -> k.eval(vals, ctx)?.let { v -> k.type.format(v, s.session) } ?: "" }
    }

    internal fun exclusionViolation(t: Table, c: ExclusionConstraint, vals: Array<Any?>, other: Array<Any?>, ctx: EvalContext, message: String): PgException {
        val names = c.elements.joinToString(", ") { it.display }
        return PgException("23P01", "$message \"${c.name}\"")
            .withDetail("Key ($names)=(${elementValues(t, c, vals, ctx)}) conflicts with ${if (message.startsWith("could not")) "key" else "existing key"} ($names)=(${elementValues(t, c, other, ctx)}).")
            .onConstraint(t.schema, t.name, c.name)
    }

    /** A deferred exclusion constraint is checked when the transaction ends, against the row's latest version. */
    private fun deferExclusion(t: Table, c: ExclusionConstraint, v: RowVersion) = s.queueDeferred(EngineSession.DeferredCheck(c.name) {
        var x = v; while (true) x = x.next ?: break
        if (alive(x)) {
            val ctx = EvalContext(emptyArray(), s)
            val k = exclusionKey(t, c, x.values, ctx) ?: return@DeferredCheck
            c.index[k]?.let { l -> synchronized(l) { l.toList() } }?.firstOrNull { it !== x && alive(it) && exclusionConflicts(t, c, x.values, it.values, ctx) }?.let { throw exclusionViolation(t, c, x.values, it.values, ctx, "conflicting key value violates exclusion constraint") }
        }
    })

    private fun uniqueViolation(t: Table, c: UniqueConstraint, vals: Array<Any?>, k: List<Any?>) =
        PgException(SqlState.UNIQUE_VIOLATION, "duplicate key value violates unique constraint \"${c.name}\"")
            .withDetail("Key (${if (c.keyExprs == null) c.columns.joinToString(", ") { t.columns[it].name } else c.keyExprs!!.joinToString(", ") { s.keyDetail(t, it) }})=(${if (c.keyExprs == null) c.columns.joinToString(", ") { vals[it]?.let { v -> t.columns[it].type.format(v, s.session) } ?: "" } else { val ctx = EvalContext(emptyArray(), s); c.bound(t, s.session).first.joinToString(", ") { b -> b.eval(vals, ctx)?.let { v -> b.type.format(v, s.session) } ?: "" } }}) already exists.").onConstraint(t.schema, t.name, c.name)

    // ---- deferred checks: postponed to the end of the transaction or SET CONSTRAINTS ... IMMEDIATE -------------------------------------------------

    /** The child row [v] still needs a parent when the transaction ends (the row may have been replaced or deleted by then: the check follows it to its latest version). */
    private fun deferChild(fk: ForeignKey, v: RowVersion) = s.queueDeferred(EngineSession.DeferredCheck(fk.name) {
        var x = v; while (true) x = x.next ?: break
        if (alive(x)) checkParentExists(fk, x.values)
    })

    private fun deferUnique(t: Table, c: UniqueConstraint, k: List<Any?>) = s.queueDeferred(EngineSession.DeferredCheck(c.name) {
        val live = c.index[k]?.let { l -> synchronized(l) { l.toList() } }?.filter { alive(it) } ?: emptyList()
        if (live.size > 1) throw uniqueViolation(t, c, live.last().values, k)
    })

    /** A deferred NO ACTION foreign key: the referenced row may be deleted or re-keyed as long as, at the end, no child is left without a parent. */
    private fun deferParent(fk: ForeignKey, oldVals: Array<Any?>) = s.queueDeferred(EngineSession.DeferredCheck(fk.name) {
        val key = keyOf(fk.refColumns, oldVals) ?: return@DeferredCheck
        if (children(fk, key).isEmpty()) return@DeferredCheck
        val parentKey = fk.refTable.constraints.firstOrNull { it.columns == fk.refColumns } ?: return@DeferredCheck
        val stillThere = parentKey.index[key]?.let { l -> synchronized(l) { l.toList() } }?.any { alive(it) } == true
        if (!stillThere) throw referenced(fk, oldVals)
    })

    /** A parent version worth locking: created by a committed or own transaction and not already deleted for good (an in-progress deleter is left to the lock to wait for). */
    private fun candidateParent(v: RowVersion): Boolean {
        run {
            val xmin = v.xmin
            // a parent row inserted by a transaction that is still running does not exist for this check (Postgres does not wait for it: the child insert fails at once)
            if (!own(xmin) && mgr.statusOf(xmin) != TransactionManager.Status.COMMITTED) return false
            val xmax = v.xmax
            return xmax == 0L || (!own(xmax) && mgr.statusOf(xmax) != TransactionManager.Status.COMMITTED)
        }
    }

    private fun checkParentExists(fk: ForeignKey, vals: Array<Any?>) {
        val key = keyOf(fk.columns, vals) ?: return          // MATCH SIMPLE: any NULL column skips the check
        if (fk.refTable === fk.table && keyOf(fk.refColumns, vals) == key) return          // a row that references itself is its own parent (the server checks after the row is in)
        val parentKey = fk.refTable.constraints.firstOrNull { it.columns == fk.refColumns } ?: throw PgException("42830", "there is no unique constraint matching given keys for referenced table \"${fk.refTable.name}\"")
        // the child needs the parent row to keep existing: FOR KEY SHARE on it (conflicts only with a delete or key update, waits for them to end)
        val found = parentKey.index[key]?.let { l -> synchronized(l) { l.toList() } }?.any { cand -> candidateParent(cand) && lockRow(fk.refTable, cand, LockMode.KEY_SHARE, false) { nv -> keyOf(fk.refColumns, nv) == key } != null } ?: false
        if (!found) throw PgException(SqlState.FOREIGN_KEY_VIOLATION, "insert or update on table \"${fk.table.name}\" violates foreign key constraint \"${fk.name}\"")
            .withDetail("Key (${fk.columns.joinToString(", ") { fk.table.columns[it].name }})=(${fk.columns.joinToString(", ") { vals[it]?.let { v -> fk.table.columns[it].type.format(v, s.session) } ?: "" }}) is not present in table \"${fk.refTable.name}\".").onConstraint(fk.table.schema, fk.table.name, fk.name)
    }

    /** Live child rows of [fk] whose key equals [key] (compared by SQL value). */
    private fun children(fk: ForeignKey, key: List<Any?>): List<RowVersion> =
        fk.table.data.scan().filter { v -> keyOf(fk.columns, v.values) == key && alive(v) }

    private fun referencing(t: Table): List<ForeignKey> = db.allTables().flatMap { it.foreignKeys }.filter { it.refTable === t }

    /** After a row of [t] was deleted: apply or enforce the actions of foreign keys that reference it. */
    fun deleteEffects(t: Table, oldVals: Array<Any?>, ctx: EvalContext) {
        for (fk in referencing(t)) {
            val key = keyOf(fk.refColumns, oldVals) ?: continue
            val kids = children(fk, key)
            if (kids.isEmpty()) continue
            when (fk.onDelete) {
                FkAction.NO_ACTION, FkAction.RESTRICT -> if (fk.onDelete == FkAction.NO_ACTION && s.isDeferred(fk.name, fk.deferrable, fk.initiallyDeferred)) deferParent(fk, oldVals) else throw referenced(fk, oldVals)
                FkAction.CASCADE -> for (kid in kids) claim(fk.table, kid) { true }?.let { deleteEffects(fk.table, it.values, ctx) }
                FkAction.SET_NULL, FkAction.SET_DEFAULT -> for (kid in kids) setChildColumns(fk, kid, ctx, nullOut = fk.onDelete == FkAction.SET_NULL)
            }
        }
    }

    /** After an update of [t] from [oldVals] to [newVals]: children of a changed referenced key are blocked, cascaded or nulled according to ON UPDATE. */
    private fun referencedKeyChanged(t: Table, oldVals: Array<Any?>, newVals: Array<Any?>, ctx: EvalContext) {
        for (fk in referencing(t)) {
            val oldKey = keyOf(fk.refColumns, oldVals) ?: continue
            if (oldKey == keyOf(fk.refColumns, newVals)) continue
            val kids = children(fk, oldKey)
            if (kids.isEmpty()) continue
            when (fk.onUpdate) {
                FkAction.NO_ACTION, FkAction.RESTRICT -> if (fk.onUpdate == FkAction.NO_ACTION && s.isDeferred(fk.name, fk.deferrable, fk.initiallyDeferred)) deferParent(fk, oldVals) else throw referenced(fk, oldVals)
                FkAction.CASCADE -> for (kid in kids) claim(fk.table, kid) { true }?.let { old ->
                    val nv = old.values.copyOf(); fk.columns.forEachIndexed { i, c -> nv[c] = newVals[fk.refColumns[i]] }
                    old.next = insertRow(fk.table, nv, ctx, emptyList(), replacing = old)
                }
                FkAction.SET_NULL, FkAction.SET_DEFAULT -> for (kid in kids) setChildColumns(fk, kid, ctx, nullOut = fk.onUpdate == FkAction.SET_NULL)
            }
        }
    }

    private fun setChildColumns(fk: ForeignKey, kid: RowVersion, ctx: EvalContext, nullOut: Boolean) {
        val old = claim(fk.table, kid) { true } ?: return
        val nv = old.values.copyOf()
        for (c in fk.columns) nv[c] = if (nullOut) null else fk.table.columns[c].effectiveDefault?.let { d -> Analyzer(s.session).let { an -> an.coerce(an.bind(d, Scope.EMPTY), fk.table.columns[c].type, true).eval(emptyArray(), ctx) } }
        old.next = insertRow(fk.table, nv, ctx, emptyList(), replacing = old)
    }

    private fun referenced(fk: ForeignKey, oldVals: Array<Any?>) =
        PgException(SqlState.FOREIGN_KEY_VIOLATION, "update or delete on table \"${fk.refTable.name}\" violates foreign key constraint \"${fk.name}\" on table \"${fk.table.name}\"")
            .withDetail("Key (${fk.refColumns.joinToString(", ") { fk.refTable.columns[it].name }})=(${fk.refColumns.joinToString(", ") { oldVals[it]?.let { v -> fk.refTable.columns[it].type.format(v, s.session) } ?: "" }}) is still referenced from table \"${fk.table.name}\".").onConstraint(fk.refTable.schema, fk.refTable.name, fk.name)

    enum class WaitPolicy { WAIT, NOWAIT, SKIP }

    private fun addLock(v: RowVersion, e: LockEntry) {
        // called under the table lock: drop entries of ended transactions and weaker entries of this transaction, then add; also on the versions that replace v
        var x: RowVersion? = v
        while (x != null) {
            val keep = x.lockers.filter { old -> mgr.statusOf(old.xid) == TransactionManager.Status.ACTIVE && !(own(old.xid) && old.mode.ordinal <= e.mode.ordinal) }
            x.lockers = (keep + e).toTypedArray()
            x = x.next
        }
    }

    /**
     * Takes [mode] on the row version [v0], the one place row locks, UPDATE and DELETE meet. With [forWrite] the version is claimed for update or
     * delete (`xmax`); otherwise a lock entry is recorded (FOR UPDATE, FOR SHARE, foreign-key checks). A conflicting holder is waited for, refused
     * (NOWAIT, 55P03) or skipped (SKIP LOCKED) according to [policy]. If the row was updated while we waited, the newest version is used after
     * [recheck] approves it (READ COMMITTED); a row deleted meanwhile, or skipped, gives null. Returns the version that is now locked.
     */
    fun lockRow(t: Table, v0: RowVersion, mode: LockMode, forWrite: Boolean, policy: WaitPolicy = WaitPolicy.WAIT, recheck: (Array<Any?>) -> Boolean = { true }): RowVersion? {
        var v = v0
        val me = LockWaiter(xid)
        var queuedOn: RowVersion? = null
        fun leaveQueue() { synchronized(t.data.lock) { queuedOn?.waitQueue?.remove(me); if (queuedOn?.waitQueue?.isEmpty() == true) queuedOn!!.waitQueue = null; queuedOn = null; (t.data.lock as Object).notifyAll() } }
        val timeoutMs = s.lockTimeoutMs
        val deadline = if (timeoutMs > 0) System.nanoTime() + timeoutMs * 1_000_000 else Long.MAX_VALUE
        try {
            while (true) {
                var blocker = 0L; var gone = false; var follow: RowVersion? = null; var granted = false; var queuedBehind = false
                synchronized(t.data.lock) {
                    val x = v.xmax
                    if (x != 0L) {
                        val st = mgr.statusOf(x)
                        if (st != TransactionManager.Status.ABORTED) {
                            if (own(x)) gone = true                                                  // already deleted or replaced by this transaction
                            else if (st == TransactionManager.Status.COMMITTED) {
                                // the version we saw was replaced or deleted by a transaction that committed after our snapshot: READ COMMITTED follows the chain, REPEATABLE READ gives up
                                if (s.repeatableRead) throw PgException("40001", "could not serialize access due to concurrent update")
                                follow = v.next; gone = follow == null
                            }
                            else if (mode.conflictsWith(v.xmaxMode)) blocker = x                    // an in-progress update or delete
                        }
                    }
                    if (!gone && follow == null && blocker == 0L) for (e in v.lockers) if (!own(e.xid) && mgr.statusOf(e.xid) == TransactionManager.Status.ACTIVE && mode.conflictsWith(e.mode)) { blocker = e.xid; break }
                    if (!gone && follow == null) {
                        val q = v.waitQueue
                        val head = q?.peekFirst()
                        queuedBehind = blocker == 0L && head != null && head !== me          // free now, but others were waiting first
                        if (blocker == 0L && !queuedBehind) {
                            if (forWrite) { v.xmax = xid; v.xmaxMode = mode; v.next = null; db.noteWrite() } else addLock(v, LockEntry(xid, mode))
                            granted = true
                        } else if (policy == WaitPolicy.WAIT && queuedOn !== v) {
                            queuedOn?.let { old -> old.waitQueue?.remove(me); if (old.waitQueue?.isEmpty() == true) old.waitQueue = null }
                            (v.waitQueue ?: java.util.ArrayDeque<LockWaiter>().also { v.waitQueue = it }).addLast(me); queuedOn = v
                        }
                    }
                }
                when {
                    granted -> return v
                    gone -> return null
                    follow != null -> { leaveQueue(); v = follow!!; if (!recheck(v.values)) return null }
                    else -> when (policy) {
                        WaitPolicy.NOWAIT -> throw PgException("55P03", "could not obtain lock on row in relation \"${t.name}\"")
                        WaitPolicy.SKIP -> return null
                        WaitPolicy.WAIT -> {
                            // wait for our turn at the head of the row's queue, then for the holder to finish
                            val lockObj = t.data.lock as Object
                            // while queued behind another waiter we wait for that waiter (Postgres's deadlock graph has the same edge); at the head we wait for the holder
                            val head = v.waitQueue?.peekFirst()
                            val waitsOn = if (head != null && head !== me) head.xid else blocker
                            if (waitsOn != 0L) s.markWaiting(waitsOn)
                            try {
                                var checked = false
                                val waitStart = System.nanoTime()
                                s.waitMonitor = lockObj
                                synchronized(lockObj) {
                                    while (v.waitQueue?.peekFirst().let { it != null && it !== me }) {
                                        val left = (deadline - System.nanoTime()) / 1_000_000
                                        if (left <= 0) throw PgException("55P03", "canceling statement due to lock timeout")
                                        lockObj.wait(minOf(left, 50))                                   // short slices so a cancel or statement_timeout is noticed
                                        s.checkCancel()
                                        if (!checked && (System.nanoTime() - waitStart) / 1_000_000 >= s.deadlockTimeoutMs && v.waitQueue?.peekFirst().let { it != null && it !== me }) { checked = true; s.checkDeadlock() }
                                    }
                                }
                                if (blocker != 0L) s.waitFor(blocker, if (deadline == Long.MAX_VALUE) 0 else maxOf(1, (deadline - System.nanoTime()) / 1_000_000))
                            } finally { s.waitMonitor = null; s.markWaiting(0) }
                        }
                    }
                }
            }
        } finally { leaveQueue() }
    }

    /** Claims [v0] for update or delete by this transaction (see [lockRow]); null if the row is gone. */
    fun claim(t: Table, v0: RowVersion, mode: LockMode = LockMode.UPDATE, recheck: (Array<Any?>) -> Boolean): RowVersion? = lockRow(t, v0, mode, true, WaitPolicy.WAIT, recheck)?.also { s.ssiWrite(t, it, null) }

    /** Columns of any unique index usable as a foreign-key target: changing one is a "key update" (needs the strongest lock), anything else a NO KEY UPDATE. */
    fun keyColumns(t: Table): Set<Int> = t.constraints.filter { it.keyExprs == null && it.where == null }.flatMap { it.columns }.toSet()

    private fun updateMode(t: Table, old: Array<Any?>, new: Array<Any?>): LockMode =
        if (keyColumns(t).any { old[it] != new[it] }) LockMode.UPDATE else LockMode.NO_KEY_UPDATE

    fun matching(t: Table, filter: Bound?, ctx: EvalContext, probe: ((EvalContext) -> List<RowVersion>?)? = null): List<RowVersion> {
        val snap = s.snapshot()
        probe?.invoke(ctx)?.let { cands -> return cands.filter { ctx.env.tick(); it.visibleTo(snap) && (filter == null || filter.eval(it.values, ctx) == true) } }
        return t.data.scan().filter { ctx.env.tick(); it.visibleTo(snap) && (filter == null || filter.eval(it.values, ctx) == true) }
    }
}
