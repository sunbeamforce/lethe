// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * EXPLAIN prints a plan only when every part of it was built by a rule that was checked against PostgreSQL 16; anything else is refused with SQLSTATE 0A000
 * naming the construct, so a wrong plan is never printed in silence. `-Dlethe.explain=approximate` skips the check (the plan is then a best effort, announced by a NOTICE).
 */
internal object ExplainGuard {
    fun approximate() = System.getProperty("lethe.explain") == "approximate"

    private val comparison = setOf("=", "<>", "!=", "<", ">", "<=", ">=")
    private val inverse = mapOf("=" to "<>", "<>" to "=", "!=" to "=", "<" to ">=", ">" to "<=", "<=" to ">", ">=" to "<")
    private val operators = comparison + setOf("+", "-", "*", "/", "%", "||", "~", "~*", "!~", "!~*")
    private val functions = setOf("lower", "upper", "abs", "length")
    private val aggregates = setOf("count", "sum", "avg", "min", "max")
    /** The options whose output Lethe produces exactly (the others change the plan text and are refused). */
    private val knownOptions = setOf("costs", "analyze", "timing", "summary", "buffers", "settings", "format")

    /** `NOT (a > b)` is printed by the server as `a <= b`: the same rewrite, applied before planning. */
    fun fold(e: Expr?): Expr? = when (e) {
        null -> null
        is Expr.Not -> { val a = e.arg
            if (a is Expr.Binary && a.op in inverse) Expr.Binary(inverse.getValue(a.op), a.left, a.right)
            else if (a is Expr.IsNull) Expr.IsNull(a.arg, !a.negated)
            else Expr.Not(fold(a)!!) }
        is Expr.And -> Expr.And(e.args.map { fold(it)!! })
        is Expr.Or -> Expr.Or(e.args.map { fold(it)!! })
        else -> e
    }

    /** `date '2020-03-01'` is a string constant of type date: the server prints it as `'2020-03-01'::date`. */
    private fun plainDates(e: Expr?): Expr? = when (e) {
        null -> null
        is Expr.Cast -> { val a = e.arg; if (a is Expr.Const && a.kind == Expr.Const.Kind.STRING && e.type.name == "date" && !e.type.isArray) a else e }
        is Expr.Binary -> Expr.Binary(e.op, plainDates(e.left)!!, plainDates(e.right)!!)
        is Expr.And -> Expr.And(e.args.map { plainDates(it)!! })
        is Expr.Or -> Expr.Or(e.args.map { plainDates(it)!! })
        is Expr.Like -> e.copy(arg = plainDates(e.arg)!!, pattern = plainDates(e.pattern)!!)
        else -> e
    }

    /** ORDER BY a column the WHERE clause fixes to a constant is no ordering at all: the server drops it (and its Sort). */
    private fun dropFixedOrder(q: S.Select): S.Select {
        if (q.orderBy.isEmpty() || q.where == null) return q
        val fixed = conjuncts(q.where).mapNotNull { c -> (c as? Expr.Binary)?.takeIf { it.op == "=" }?.let { b -> if (b.left is Expr.ColumnRef && b.right is Expr.Const) (b.left as Expr.ColumnRef).name else if (b.right is Expr.ColumnRef && b.left is Expr.Const) (b.right as Expr.ColumnRef).name else null } }.toSet()
        val keep = q.orderBy.filterNot { (it.expr as? Expr.ColumnRef)?.name in fixed }
        return if (keep.size == q.orderBy.size) q else q.copy(orderBy = keep)
    }

    fun foldStatement(q: S): S = when (q) {
        is S.Select -> dropFixedOrder(if (q.where == null) q else q.copy(where = plainDates(fold(q.where))))
        is S.Update -> if (q.where == null) q else q.copy(where = plainDates(fold(q.where)))
        is S.Delete -> if (q.where == null) q else q.copy(where = plainDates(fold(q.where)))
        else -> q
    }

    /** `flag = true` is printed `flag` and `flag = false` `NOT flag`. */
    fun boolText(e: Expr.Binary): String? { if (!isBoolEq(e)) return null; val v = (e.right as Expr.Const).text; return (e.left as Expr.ColumnRef).name.let { if (v == "true") it else "(NOT $it)" } }

    private fun refuse(what: String): Nothing = throw PgException("0A000", "EXPLAIN of $what is not supported yet")

    /** The name of the first construct in [e] that EXPLAIN cannot print exactly, or null. */
    /** Resolves a column's type (qualifier, name) for the statement being checked; set by [check]. */
    private var columnType: (String?, String) -> PgType? = { _, _ -> null }
    private var singleTable = true
    /** Set by the planner: PostgreSQL 17 changed the costing of array conditions and folds some null tests, which are not modelled yet. */
    var seventeen = false

    private fun isIntegerType(ty: PgType?) = ty === Int2 || ty === Int4 || ty === Int8
    private fun isTextType(ty: PgType?) = ty === Text || ty is VarcharType
    private fun typeOfOperand(e: Expr): PgType? = (e as? Expr.ColumnRef)?.let { columnType(it.qualifier, it.name) }

    /** Can a constant of this kind be compared with a column of this type and printed exactly? */
    private fun comparable(ty: PgType?, c: Expr.Const): Boolean = when {
        ty == null -> false
        c.kind == Expr.Const.Kind.NULL -> true
        isIntegerType(ty) -> c.kind == Expr.Const.Kind.INTEGER
        isTextType(ty) -> c.kind == Expr.Const.Kind.STRING
        ty === Date -> c.kind == Expr.Const.Kind.STRING
        ty === Bool -> c.kind == Expr.Const.Kind.BOOLEAN
        ty is NumericType -> c.kind == Expr.Const.Kind.INTEGER || c.kind == Expr.Const.Kind.NUMERIC
        else -> false
    }

    fun problem(e: Expr?, allowAggregates: Boolean = false): String? {
        var found: String? = null
        if (e != null) AstWalk.visit(e) { n, _ ->
            if (found != null) return@visit
            found = when (n) {
                is Expr.IsNull -> if (seventeen && !singleTable) "an IS NULL test in a join under PostgreSQL 17" else null
                is Expr.In -> if (seventeen) "an IN list under PostgreSQL 17" else if (n.negated) "NOT IN with a list" else if (n.values.all { it is Expr.Const } && n.arg is Expr.ColumnRef && n.values.all { v -> comparable(typeOfOperand(n.arg), v as Expr.Const) }) null else "an IN list of this type"
                is Expr.Coalesce, is Expr.Distinct -> "COALESCE or IS DISTINCT FROM"
                is Expr.Const, is Expr.ColumnRef, is Expr.And, is Expr.Or, is Expr.IsNull, is Expr.Like -> null
                is Expr.Cast -> if (n.arg is Expr.ColumnRef && n.type.name in setOf("text") && !n.type.isArray) null else "a cast"
                is Expr.Unary -> "a unary operator"
                is Expr.Binary -> when {
                    n.op !in operators -> "operator ${n.op}"
                    n.op in comparison -> {
                        val l = n.left; val r = n.right
                        when {
                            l is Expr.Const && r is Expr.ColumnRef -> if (comparable(typeOfOperand(r), l)) null else "a comparison of this column type with a constant"
                            r is Expr.Const && l is Expr.ColumnRef -> if (comparable(typeOfOperand(l), r)) null else "a comparison of this column type with a constant"
                            l is Expr.ColumnRef && r is Expr.ColumnRef && (singleTable || (l.qualifier != null && l.qualifier == r.qualifier)) -> "a comparison of two columns of one table"          // the server sorts and groups by the first column of such an equivalence class
                            l is Expr.ColumnRef && r is Expr.ColumnRef -> if (typeOfOperand(l) === typeOfOperand(r) && (isIntegerType(typeOfOperand(l)) || isTextType(typeOfOperand(l)))) null else "a comparison of two columns of these types"
                            else -> "a comparison of expressions"
                        }
                    }
                    n.op == "||" || n.op in setOf("~", "~*", "!~", "!~*") -> if ((n.left is Expr.ColumnRef && isTextType(typeOfOperand(n.left))) && n.right is Expr.Const) null else "a text operator on this operand"
                    else -> if (listOf(n.left, n.right).all { o -> (o is Expr.ColumnRef && isIntegerType(typeOfOperand(o))) || (o is Expr.Const && o.kind == Expr.Const.Kind.INTEGER) }) null else "arithmetic on these types"
                }
                is Expr.Call -> when {
                    n.over != null -> "a window function"
                    n.filter != null || n.aggOrder.isNotEmpty() || n.distinct || n.variadic -> "this function call"
                    n.name.name in functions -> null
                    allowAggregates && n.name.name in aggregates -> null
                    else -> "the function ${n.name.name}"
                }
                is Expr.Not -> "NOT of this expression"
                is Expr.SubQuery -> "a sub-select"
                is Expr.AnyAll -> "ANY or ALL with an array"
                is Expr.Case -> "CASE"
                is Expr.RowCtor -> "a row comparison"
                is Expr.Param -> "a query parameter"          // the server plans with the bound value shown, Lethe would print $1
                is com.sunbeamforce.lethe.sql.TypeRef, is com.sunbeamforce.lethe.sql.QName, is com.sunbeamforce.lethe.sql.SelectItem, is com.sunbeamforce.lethe.sql.OrderBy -> null
                else -> n.javaClass.simpleName
            }
        }
        return found
    }

    private fun conjunctsOf(e: Expr?): List<Expr> = when (e) { null -> emptyList(); is Expr.And -> e.args.flatMap { conjunctsOf(it) }; else -> listOf(e) }

    private fun isBoolEq(c: Expr) = c is Expr.Binary && c.op == "=" && c.left is Expr.ColumnRef && (c.right as? Expr.Const)?.kind == Expr.Const.Kind.BOOLEAN
    private fun isFixing(c: Expr) = !isBoolEq(c) && c is Expr.Binary && c.op == "=" && ((c.left is Expr.ColumnRef && c.right is Expr.Const) || (c.right is Expr.ColumnRef && c.left is Expr.Const))

    /** The cost the server gives a condition when it sorts them (cheapest first, ties in the original order): null tests and bare booleans are free, an operator or function costs 1, a list `= ANY` costs its length. */
    private fun cost(e: Expr): Int = when (e) {
        is Expr.IsNull, is Expr.ColumnRef, is Expr.Const -> 0
        is Expr.In -> e.values.size
        is Expr.Or -> e.args.sumOf { cost(it) }
        is Expr.And -> e.args.sumOf { cost(it) }
        is Expr.Binary -> if (isBoolEq(e)) 0 else 1 + cost(e.left) + cost(e.right)
        is Expr.Call -> 1 + e.args.sumOf { cost(it) }
        is Expr.Cast -> 1 + cost(e.arg)
        is Expr.Like -> 1 + cost(e.arg)
        else -> 1
    }

    /**
     * The order the server evaluates conditions in: the ones written in the query first, then the `column = constant` ones it derives from equivalence classes
     * (they come last, the same condition moves to the end even when written first), then a stable sort by cost.
     */
    fun orderQuals(quals: List<Expr>): List<Expr> = quals.filterNot { isFixing(it) } + quals.filter { isFixing(it) }
    /** The conditions of a `Filter:` line (not of an index) are evaluated cheapest first. */
    fun filterOrder(quals: List<Expr>): List<Expr> = quals.sortedBy { cost(it) }

    private fun colOf(c: Expr): String? = (c as? Expr.Binary)?.let { b -> (b.left as? Expr.ColumnRef)?.name ?: (b.right as? Expr.ColumnRef)?.name }

    /** Conditions that repeat, contradict or imply each other on one column are simplified by the server in ways Lethe does not model yet. */
    private fun redundant(quals: List<Expr>): Boolean {
        if (quals.size != quals.distinct().size) return true
        for ((col, cs) in quals.filter { it is Expr.Binary || it is Expr.In || it is Expr.Like }.groupBy { (if (it is Expr.In) (it.arg as? Expr.ColumnRef)?.name else if (it is Expr.Like) (it.arg as? Expr.ColumnRef)?.name else colOf(it)) ?: "" }) {
            if (col.isEmpty() || cs.size < 2) continue
            if (cs.any { it is Expr.Like }) return true          // a prefix pattern becomes an index range that implies or contradicts the other conditions on the column
            val ops = cs.map { (it as? Expr.Binary)?.op ?: "in" }
            if ("=" in ops || "in" in ops) return true
            if ("<>" in ops && ops.size > 1) return true
            val lower = cs.filter { (it as Expr.Binary).op in setOf(">", ">=") }.mapNotNull { constOf(it) }
            val upper = cs.filter { (it as Expr.Binary).op in setOf("<", "<=") }.mapNotNull { constOf(it) }
            for (l in lower) for (u in upper) { val a = l.toBigDecimalOrNull(); val b = u.toBigDecimalOrNull(); if (a != null && b != null && a > b) return true; if (a == null && b == null && l > u) return true }
            if (lower.size > 1 || upper.size > 1) return true
        }
        return false
    }
    private fun constOf(c: Expr): String? = ((c as Expr.Binary).right as? Expr.Const)?.text ?: (c.left as? Expr.Const)?.text

    private fun hasColumn(e: Expr): Boolean { var any = false; AstWalk.visit(e) { n, _ -> if (n is Expr.ColumnRef) any = true }; return any }
    private fun conjuncts(e: Expr?): List<Expr> = when (e) { null -> emptyList(); is Expr.And -> e.args.flatMap { conjuncts(it) }; else -> listOf(e) }

    fun check(q: S, notNull: (String) -> Boolean = { false }, relation: (com.sunbeamforce.lethe.sql.TableRef) -> String? = { null }, colType: (String?, String) -> PgType? = { _, _ -> null }) {
        columnType = colType
        singleTable = when (q) {
            is S.Select -> { var n = 0; q.from.forEach { f -> AstWalk.visit(f) { x, _ -> if (x is com.sunbeamforce.lethe.sql.TableRef) n++ } }; n <= 1 }
            else -> true
        }
        fun expr(e: Expr?, agg: Boolean = false) { problem(e, agg)?.let { refuse(it) } }
        fun filter(e: Expr?) {
            expr(e); conjuncts(e).forEach { if (!hasColumn(it)) refuse("a filter that mentions no column") }
            AstWalk.visit(e) { n, _ -> if (n is Expr.IsNull) { val c = n.arg; if (c is Expr.ColumnRef && notNull(c.name)) refuse("IS NULL on a NOT NULL column") } }
        }
        fun rel(r: com.sunbeamforce.lethe.sql.TableRef) { relation(r)?.let { refuse(it) } }
        fun select(s: S.Select) {
            s.from.forEach { f -> AstWalk.visit(f) { n, _ -> if (n is com.sunbeamforce.lethe.sql.TableRef) rel(n) } }
            if (s.distinct && !(s.where == null && s.orderBy.isEmpty() && s.limit == null && s.items.size == 1 && s.items[0].let { it is com.sunbeamforce.lethe.sql.SelectItem.Item && it.expr is Expr.ColumnRef })) refuse("DISTINCT other than of one column of a whole table")
            if (s.groupBy.any { it !is Expr.ColumnRef }) refuse("GROUP BY of anything but a column")
            val fixedCols = conjunctsOf(s.where).filter { isFixing(it) }.mapNotNull { colOf(it) }.toSet()
            if (s.groupBy.any { (it as Expr.ColumnRef).name in fixedCols }) refuse("GROUP BY of a column the WHERE clause fixes")
            if (redundant(conjunctsOf(s.where))) refuse("conditions that repeat or contradict each other")
            val aggItems = s.items.mapNotNull { (it as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr as? Expr.Call }.filter { it.name.name in aggregates }
            if (aggItems.size > 1 && aggItems.any { it.name.name in setOf("min", "max") }) refuse("several aggregates including min or max")
            if (s.where != null && s.items.singleOrNull().let { it is com.sunbeamforce.lethe.sql.SelectItem.Item && (it.expr as? Expr.Call)?.name?.name in setOf("min", "max") }) refuse("min or max with a WHERE clause")
            if (s.locking.isNotEmpty()) refuse("FOR UPDATE and FOR SHARE")
            if (s.offset != null && s.limit == null) refuse("OFFSET without LIMIT")
            if (s.distinctOn.isNotEmpty()) refuse("DISTINCT ON")
            if (s.with.isNotEmpty()) refuse("WITH")
            filter(s.where)
            if (conjunctsOf(s.where).let { cs -> cs.size > 1 && cs.any { it is Expr.ColumnRef } }) refuse("a boolean column among other conditions")
            s.items.forEach { if (it is com.sunbeamforce.lethe.sql.SelectItem.Item) expr(it.expr, true) }
            s.orderBy.forEach { if (it.nullsFirst != null) refuse("NULLS FIRST or NULLS LAST"); expr(it.expr) }
            s.groupBy.forEach { expr(it) }
            expr(s.having, true)
            expr(s.limit)
            s.from.forEach { f -> AstWalk.visit(f) { n, _ -> if (n is com.sunbeamforce.lethe.sql.Join) { expr(n.on) } } }
        }
        when (q) {
            is S.Select -> select(q)
            is S.Update -> { rel(q.table); if (q.from.isNotEmpty()) refuse("UPDATE ... FROM"); if (redundant(conjunctsOf(q.where))) refuse("conditions that repeat or contradict each other"); filter(q.where); q.set.forEach { expr(it.value) } }
            is S.Delete -> { rel(q.table); if (q.using.isNotEmpty()) refuse("DELETE ... USING"); if (redundant(conjunctsOf(q.where))) refuse("conditions that repeat or contradict each other"); filter(q.where) }
            is S.Insert -> { relation(com.sunbeamforce.lethe.sql.TableRef(q.table, null))?.let { refuse(it) }; q.rows?.forEach { r -> r.forEach { expr(it) } }; q.query?.let { select(it) } }
            else -> {}
        }
    }

    /** Checks the options: those that change what is printed and are not produced yet are refused. */
    fun checkOptions(options: Map<String, String>) {
        for ((k, v) in options) {
            if (k !in knownOptions) refuse("the option $k")
            if (k == "format" && v != "text") refuse("FORMAT $v")
            if (k == "buffers" && v in setOf("true", "on") && options["analyze"] in setOf("true", "on")) refuse("BUFFERS with ANALYZE")
        }
    }
}
