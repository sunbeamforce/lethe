// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.FromItem
import com.sunbeamforce.lethe.sql.Join
import com.sunbeamforce.lethe.sql.JoinType
import com.sunbeamforce.lethe.sql.SelectItem
import com.sunbeamforce.lethe.sql.SetOperator
import com.sunbeamforce.lethe.sql.Statement as S
import com.sunbeamforce.lethe.sql.SubSelect
import com.sunbeamforce.lethe.sql.TableRef

/**
 * `pg_get_viewdef`: the query of a view written the way PostgreSQL's rule printer writes it (a select list of one column per line, qualified names when
 * there is more than one relation, every operator parenthesised, or, in pretty mode, only where precedence needs it). It covers the common query shapes
 * and refuses the rest, because a definition that looks right and is not is worse than none.
 */
internal class ViewDeparser(private val s: EngineSession, private val pretty: Boolean) {
    class Unsupported(val what: String) : RuntimeException(what, null, false, false)
    companion object {
        private val LITERAL_TYPES = setOf(
            "date", "timestamp without time zone", "timestamp with time zone", "time without time zone",
            "time with time zone", "interval", "uuid", "inet", "cidr",
        )

        /** The definition of [v] as `pg_views` shows it, or null for a view this cannot write exactly. */
        fun definitionOrNull(s: EngineSession, v: View): String? = try { ViewDeparser(s, false).view(v) } catch (e: Unsupported) { null } catch (e: PgException) { null } catch (e: RuntimeException) { null }
    }

    /** One expression of a table (a CHECK, an index predicate, a trigger's WHEN, a default) written as the server does, or null when this cannot write it exactly. */
    fun forRelation(rel: Relation, e: Expr, alias: String? = null): String? = try {
        expr(e, Ctx(Queries.scopeOf(rel, alias), Analyzer(s.session), false), null, Prec.NONE)
    } catch (x: Unsupported) { null } catch (x: PgException) { null } catch (x: RuntimeException) { null }

    /** A trigger's WHEN condition, whose columns are those of the table's `new` and `old` rows. */
    fun forTrigger(rel: Relation, e: Expr): String? = try {
        expr(e, Ctx(Scope(Queries.scopeOf(rel, "new").columns + Queries.scopeOf(rel, "old").columns), Analyzer(s.session), true), null, Prec.NONE)
    } catch (x: Unsupported) { null } catch (x: PgException) { null } catch (x: RuntimeException) { null }

    private fun no(what: String): Nothing = throw Unsupported(what)
    private fun ident(n: String) = Library.quoteIdent(n)
    private fun typeName(t: PgType): String = when (t) {
        is NumericType -> if (t.precision != null) "numeric(${t.precision},${t.scale ?: 0})" else "numeric"
        else -> TypeSupport.display(t)
    }

    fun view(v: View): String = select(v.query, nested = false, forcePrefix = false, outerNames = null)

    // ---- queries --------------------------------------------------------------------------------------------------------------------

    private fun select(q: S.Select, nested: Boolean, forcePrefix: Boolean, outerNames: List<String>?, outer: Ctx? = null, ctes: Map<String, S.Select> = emptyMap()): String {
        val with = if (q.with.isEmpty()) "" else {
            if (q.with.size != 1 || q.withRecursive || q.with[0].modifying != null || q.with[0].columnNames.isNotEmpty()) no("this WITH clause")
            val c = q.with[0]
            " WITH ${ident(c.name)} AS (\n        " + indent(select(c.query, nested = true, forcePrefix = false, outerNames = null).removeSuffix(";")) + "\n        )\n"
        }
        if (q.values != null || q.locking.isNotEmpty() || q.distinctOn.isNotEmpty() || q.withTies) no("this kind of query")
        q.setOp?.let { so ->
            val op = when (so.op) { SetOperator.UNION -> "UNION"; SetOperator.INTERSECT -> "INTERSECT"; SetOperator.EXCEPT -> "EXCEPT" } + (if (so.all) " ALL" else "")
            val left = select(so.left, nested, true, null)
            val leftNames = outputNames(so.left)
            val right = select(so.right, nested, true, leftNames)
            if (q.orderBy.isNotEmpty() || q.limit != null || q.offset != null) no("ordering a set operation")
            return left.removeSuffix(";") + "\n" + op + "\n" + right.removeSuffix(";") + ";"
        }
        val a = Analyzer(s.session)
        val cteMap = ctes + q.with.associate { it.name to it.query }
        val scope = fromScope(q, a, cteMap)
        val relations = countRelations(q.from)
        val ctx = Ctx(scope, a, nested || forcePrefix || relations != 1, outer, cteMap.keys)
        val sb = StringBuilder(with).append(" SELECT ")
        if (q.distinct) sb.append("DISTINCT ")
        val items = selectItems(q.items, scope)
        val rendered = items.mapIndexed { i, (name, e) ->
            val text = expr(e, ctx, null, Prec.NONE)
            val plain = e is Expr.ColumnRef && !isRenamed(e, name, outerNames?.getOrNull(i))
            // the 1 in EXISTS (SELECT 1 ...) is written without a name
            if (plain || (nested && e is Expr.Const && name == "?column?")) text else text + " AS " + ident(outerNames?.getOrNull(i) ?: name)
        }
        // an item that starts on a line of its own (CASE) follows the comma directly
        sb.append(rendered.withIndex().joinToString("") { (i, t) -> (if (i == 0) "" else if (t.startsWith("\n")) "," else ",\n    ") + t })
        if (q.from.isNotEmpty()) sb.append("\n   FROM ").append(q.from.joinToString(",\n    ") { fromItem(it, ctx) })
        q.where?.let { sb.append("\n  WHERE ").append(expr(it, ctx, null, Prec.NONE)) }
        if (q.groupBy.isNotEmpty()) sb.append("\n  GROUP BY ").append(q.groupBy.joinToString(", ") { groupItem(it, ctx, items) })
        q.having?.let { sb.append("\n HAVING ").append(expr(it, ctx, null, Prec.NONE)) }
        if (q.orderBy.isNotEmpty()) sb.append("\n  ORDER BY ").append(q.orderBy.joinToString(", ") { ob -> orderItem(ob, ctx, items) })
        q.offset?.let { sb.append("\n OFFSET ").append(expr(it, ctx, Int8, Prec.NONE)) }
        q.limit?.let { sb.append("\n LIMIT ").append(expr(it, ctx, Int8, Prec.NONE)) }
        return sb.append(";").toString()
    }

    private fun outputNames(q: S.Select): List<String> {
        q.setOp?.let { return outputNames(it.left) }
        return selectItems(q.items, fromScope(q, Analyzer(s.session), q.with.associate { it.name to it.query })).map { it.first }
    }

    /** The columns the FROM clause provides: planned as the engine plans them, or, for a name that is a WITH query of this view, taken from that query's select list. */
    private fun fromScope(q: S.Select, a: Analyzer, ctes: Map<String, S.Select>): Scope {
        val usesCte = q.from.any { f -> f is TableRef && f.name.schema == null && f.name.name in ctes }
        if (!usesCte) return Queries(s, s.dml).planFromList(q.from, a)?.scope ?: Scope.EMPTY
        var index = 0
        return Scope(q.from.flatMap { f ->
            if (f is TableRef && f.name.name in ctes) outputNames(ctes.getValue(f.name.name)).map { n -> ScopeColumn(f.alias ?: f.name.name, n, Text, index++) } else no("a WITH query next to other relations")
        })
    }

    /** The name a select item gets when it has no alias, as PostgreSQL works it out (`FigureColname`). */
    private fun colname(e: Expr): String = when (e) {
        is Expr.ColumnRef -> e.name
        is Expr.Call -> e.name.name
        is Expr.Cast -> if (e.arg is Expr.ColumnRef || e.arg is Expr.Call || e.arg is Expr.Cast || e.arg is Expr.Case || e.arg is Expr.Coalesce) colname(e.arg).takeIf { it != "?column?" } ?: TypeSupport.display(TypeSupport.unwrap(TypeSupport.resolve(e.type))).substringBefore('(').substringBefore(' ') else TypeSupport.display(TypeSupport.unwrap(TypeSupport.resolve(e.type))).substringBefore('(').substringBefore(' ')
        is Expr.Case -> "case"
        is Expr.Coalesce -> "coalesce"
        is Expr.ArrayLiteral -> "array"
        is Expr.RowCtor -> "row"
        is Expr.SubQuery -> if (e.kind == Expr.SubQuery.Kind.EXISTS) "exists" else if (e.kind == Expr.SubQuery.Kind.ARRAY) "array" else "?column?"
        else -> "?column?"
    }

    /** The select list with `*` expanded: output name and expression of each column. */
    private fun selectItems(items: List<SelectItem>, scope: Scope): List<Pair<String, Expr>> {
        if (items.any { it is SelectItem.Star }) {
            if (items.size != 1 || (items[0] as SelectItem.Star).qualifier != null) no("a select list with *")
            return scope.columns.filter { !it.hidden }.map { it.name to (Expr.ColumnRef(it.qualifier, it.name) as Expr) }
        }
        return items.map { item -> (item as SelectItem.Item).let { (it.alias ?: colname(it.expr)) to it.expr } }
    }

    private fun isRenamed(e: Expr.ColumnRef, name: String, forced: String?) = (forced != null && forced != e.name) || name != e.name

    private fun countRelations(items: List<FromItem>): Int {
        fun count(f: FromItem): Int = when (f) { is Join -> count(f.left) + count(f.right) + 1; else -> 1 }
        return items.sumOf { count(it) }
    }

    private fun relationName(t: TableRef): String {
        val schemas = if (t.name.schema != null) listOf(s.schemaFor(t.name.schema!!)) else s.relationPath()
        val schema = schemas.firstOrNull { sc -> s.db.table(sc, t.name.name) != null || s.db.view(sc, t.name.name) != null } ?: no("a relation that is not found")
        val visible = s.relationPath().contains(schema)
        return if (visible) ident(t.name.name) else ident(schema) + "." + ident(t.name.name)
    }

    private fun fromItem(f: FromItem, ctx: Ctx): String = when (f) {
        is TableRef -> { if (f.sample != null) no("TABLESAMPLE"); (if (f.name.schema == null && f.name.name in ctx.cteNames) ident(f.name.name) else relationName(f)) + (f.alias?.let { " " + ident(it) } ?: "") }
        is Join -> join(f, ctx)
        is SubSelect -> { if (f.columnAliases.isNotEmpty() || f.lateral) no("this subquery"); "(" + subquery(f.query) + ")" + (f.alias?.let { " " + ident(it) } ?: no("a subquery without alias")) }
        else -> no("this kind of FROM item")
    }

    private fun join(j: Join, ctx: Ctx): String {
        if (j.using.isNotEmpty()) no("JOIN USING")
        val kind = when (j.type) { JoinType.INNER -> "JOIN"; JoinType.LEFT -> "LEFT JOIN"; JoinType.RIGHT -> "RIGHT JOIN"; JoinType.FULL -> "FULL JOIN"; JoinType.CROSS -> "CROSS JOIN" }
        val left = fromItem(j.left, ctx); val right = fromItem(j.right, ctx)
        val cond = j.on?.let { " ON " + (if (pretty) expr(it, ctx, null, Prec.NONE) else "(" + expr(it, ctx, null, Prec.NONE) + ")") } ?: ""
        val body = left + "\n     " + kind + " " + right + cond
        return if (pretty) body else "($body)"
    }

    /** A query nested in another: written with the nested relation names, and pushed to the right by eight columns. */
    private fun indent(text: String) = text.replace("\n", "\n        ")
    private fun subquery(q: S.Select, outer: Ctx? = null): String = indent(select(q, nested = true, forcePrefix = true, outerNames = null, outer = outer).removeSuffix(";"))

    private fun groupItem(g: Expr, ctx: Ctx, items: List<Pair<String, Expr>>): String =
        expr(g, ctx, null, Prec.NONE).let { if (pretty && (g is Expr.Binary || g is Expr.Unary)) "($it)" else it }
    private fun orderItem(ob: com.sunbeamforce.lethe.sql.OrderBy, ctx: Ctx, items: List<Pair<String, Expr>>): String {
        val sb = StringBuilder(expr(ob.expr, ctx, null, Prec.NONE))
        if (ob.descending) sb.append(" DESC")
        if (ob.nullsFirst != null && ob.nullsFirst != ob.descending) sb.append(if (ob.nullsFirst) " NULLS FIRST" else " NULLS LAST")
        return sb.toString()
    }

    // ---- expressions ----------------------------------------------------------------------------------------------------------------

    private class Ctx(val scope: Scope, val analyzer: Analyzer, val prefix: Boolean, val outer: Ctx? = null, val cteNames: Set<String> = emptySet())

    /** Operator binding strength: a child of a stronger operator needs parentheses in pretty mode. */
    private enum class Prec { NONE, OR, AND, NOT, CMP, ADD, MUL, UNARY, ATOM }

    private fun typeOf(e: Expr, ctx: Ctx): PgType? = try { ctx.analyzer.bind(e, ctx.scope).type.let { if (it === UnknownType) null else it } } catch (x: Exception) { null }

    private fun wrap(text: String, own: Prec, parent: Prec, rightOfSame: Boolean = false): String =
        if (!pretty) "($text)" else if (own < parent || (own == parent && rightOfSame && own != Prec.AND && own != Prec.OR)) "($text)" else text

    private fun precOf(op: String) = when (op) {
        "=", "<>", "!=", "<", "<=", ">", ">=", "~~", "~~*", "!~~", "!~~*" -> Prec.CMP
        "+", "-", "||" -> Prec.ADD
        "*", "/", "%" -> Prec.MUL
        "^" -> Prec.UNARY
        else -> if (s.db.allOperators().any { it.name == op }) Prec.ADD else no("the operator $op")
    }

    /** [want] is the type a bare literal takes from its place (the other side of a comparison): a string literal is written with it. */
    private fun expr(e: Expr, ctx: Ctx, want: PgType?, parent: Prec, parentOp: String? = null, isRight: Boolean = false): String = when (e) {
        is Expr.Const -> constant(e, want)
        is Expr.ColumnRef -> column(e, ctx)
        is Expr.Binary -> {
            val op = if (e.op == "!=") "<>" else e.op
            val prec = precOf(op)
            val lt = typeOf(e.left, ctx); val rt = typeOf(e.right, ctx)
            val (lc, rc) = implicitCasts(lt, rt, e.left, e.right, prec == Prec.CMP)
            val l = castIf(expr(e.left, ctx, if (e.left is Expr.Const) rt else lt, prec, op, false), lc, e.left)
            val r = castIf(expr(e.right, ctx, if (e.right is Expr.Const) lt else rt, prec, op, true), rc, e.right)
            val text = "$l $op $r"
            if (!pretty) "($text)" else if (needsParens(op, prec, parent, parentOp, isRight)) "($text)" else text
        }
        is Expr.Unary -> { val a = expr(e.arg, ctx, want, Prec.UNARY); if (e.op == "-" || e.op == "+") wrap("${e.op} $a", Prec.UNARY, parent) else no("the operator ${e.op}") }
        is Expr.And -> joinBool(e.args, " AND ", Prec.AND, ctx, parent)
        is Expr.Or -> joinBool(e.args, " OR ", Prec.OR, ctx, parent)
        is Expr.Not -> wrap("NOT " + expr(e.arg, ctx, null, Prec.NOT).let { if (!pretty) it else it }, Prec.NOT, parent)
        is Expr.IsNull -> wrap(expr(e.arg, ctx, null, Prec.CMP) + (if (e.negated) " IS NOT NULL" else " IS NULL"), Prec.CMP, parent)
        is Expr.Like -> {
            val op = (if (e.caseInsensitive) "~~*" else "~~").let { if (e.negated) "!$it" else it }
            val lt = typeOf(e.arg, ctx) ?: Text
            wrap(expr(e.arg, ctx, null, Prec.CMP) + " $op " + expr(e.pattern, ctx, lt, Prec.CMP), Prec.CMP, parent)
        }
        is Expr.In -> {
            val lt = typeOf(e.arg, ctx)
            val arr = "ARRAY[" + e.values.joinToString(", ") { expr(it, ctx, lt, Prec.NONE) } + "]"
            val left = expr(e.arg, ctx, null, Prec.CMP)
            wrap(if (e.negated) "$left <> ALL ($arr)" else "$left = ANY ($arr)", Prec.CMP, parent)
        }
        is Expr.SubQuery -> when (e.kind) {
            Expr.SubQuery.Kind.SCALAR -> ("(" + subquery(e.query, ctx) + ")").let { t -> if (pretty && parent != Prec.NONE) "($t)" else t }
            Expr.SubQuery.Kind.EXISTS -> "(EXISTS (" + subquery(e.query, ctx) + "))"
            Expr.SubQuery.Kind.ANY -> {
                val op = if (e.op == "!=") "<>" else e.op ?: "="
                "(" + expr(e.test!!, ctx, null, Prec.CMP) + (if (op == "=") " IN (" else " $op ANY (") + subquery(e.query, ctx) + "))"
            }
            else -> no("this kind of subquery")
        }
        is Expr.Distinct -> wrap(expr(e.left, ctx, typeOf(e.right, ctx), Prec.CMP) + (if (e.negated) " IS NOT DISTINCT FROM " else " IS DISTINCT FROM ") + expr(e.right, ctx, typeOf(e.left, ctx), Prec.CMP), Prec.CMP, parent)
        is Expr.Collate -> "(" + expr(e.arg, ctx, want, Prec.NONE) + " COLLATE " + ident(e.collation) + ")"
        is Expr.Cast -> cast(e, ctx)
        is Expr.Call -> call(e, ctx)
        is Expr.Coalesce -> "COALESCE(" + e.args.joinToString(", ") { expr(it, ctx, e.args.firstNotNullOfOrNull { a -> typeOf(a, ctx) } ?: want, Prec.NONE) } + ")"
        is Expr.Case -> case(e, ctx)
        is Expr.ArrayLiteral -> "ARRAY[" + e.elements.joinToString(", ") { expr(it, ctx, want, Prec.NONE) } + "]"
        is Expr.AnyAll -> {
            val lt = typeOf(e.left, ctx)
            wrap(expr(e.left, ctx, null, Prec.CMP) + " ${if (e.op == "!=") "<>" else e.op} ${if (e.all) "ALL" else "ANY"} (" + expr(e.array, ctx, lt?.let { ArrayType(it) }, Prec.NONE) + ")", Prec.CMP, parent)
        }
        else -> no("the expression ${e::class.simpleName}")
    }

    /** In pretty mode an operator below another is parenthesised when it binds looser, when it is the right operand of one of the same strength, or when either is an "other" operator such as `||`. */
    private fun needsParens(op: String, prec: Prec, parent: Prec, parentOp: String?, isRight: Boolean): Boolean {
        if (parent == Prec.NONE) return false
        if (prec < parent) return true
        if (isRight && prec == parent && prec != Prec.AND && prec != Prec.OR) return true
        if (parentOp != null) {
            val arithmetic = setOf("+", "-", "*", "/", "%")
            if (op !in arithmetic && prec != Prec.CMP && parentOp in arithmetic + "||") return true
            if (op == "||" || parentOp == "||") return prec != Prec.CMP && parent != Prec.CMP
        }
        return false
    }

    /** Whether an operand needs a cast the analyser would have added: an integer compared with a numeric becomes numeric; other differences are not written. */
    private fun implicitCasts(lt: PgType?, rt: PgType?, l: Expr, r: Expr, comparison: Boolean): Pair<PgType?, PgType?> {
        if (lt == null || rt == null || lt.oid == rt.oid) return null to null
        if (!comparison) {          // arithmetic mixes date, time and interval types without casts; only an integer with a numeric is widened
            val intsA = setOf(Int2.oid, Int4.oid, Int8.oid)
            if (rt is NumericType && lt.oid in intsA && l !is Expr.Const) return rt to null
            if (lt is NumericType && rt.oid in intsA && r !is Expr.Const) return null to lt
            return null to null
        }
        val ints = setOf(Int2.oid, Int4.oid, Int8.oid)
        if (lt.oid in ints && rt.oid in ints) return null to null
        if (rt is NumericType && lt.oid in ints) return rt to null
        if (lt is NumericType && rt.oid in ints) return null to lt
        if (TypeSupport.isTextLike(lt) && TypeSupport.isTextLike(rt)) return null to null
        no("a comparison of ${typeName(lt)} with ${typeName(rt)}")
    }
    private fun castIf(text: String, type: PgType?, e: Expr): String =
        if (type == null) text else (if (type is NumericType) "numeric" else typeName(type)).let { n -> if (pretty && (e is Expr.ColumnRef || e is Expr.Call || e is Expr.Const)) "$text::$n" else "($text)::$n" }

    private fun joinBool(args: List<Expr>, sep: String, prec: Prec, ctx: Ctx, parent: Prec): String =
        wrap(args.joinToString(sep) { expr(it, ctx, null, prec) }, prec, parent)

    private fun column(e: Expr.ColumnRef, ctx: Ctx): String {
        var c: Ctx? = ctx
        while (c != null) {
            val sc = try { c.scope.resolve(e.qualifier, e.name) } catch (x: PgException) { null }
            if (sc != null) {
                val q = e.qualifier ?: sc.qualifier
                return (if ((c === ctx && ctx.prefix || c !== ctx) && q != null) ident(q) + "." else "") + ident(sc.name)          // a column of an enclosing query is always qualified
            }
            c = c.outer
        }
        no("a column that is not found")
    }

    /** A string literal next to a value of this type is written as a constant of that type. */
    private fun literalTyped(t: PgType): Boolean = TypeSupport.isTextLike(t) || typeName(t) in LITERAL_TYPES

    private fun constant(e: Expr.Const, want: PgType?): String = when (e.kind) {
        Expr.Const.Kind.INTEGER -> if (e.text!!.toBigInteger().let { it > Int.MAX_VALUE.toBigInteger() || it < Int.MIN_VALUE.toBigInteger() }) "'" + e.text + "'::bigint" else e.text!!
        Expr.Const.Kind.NUMERIC -> if (e.text!!.all { it.isDigit() || it == '-' } && e.text.toBigInteger().let { it >= Long.MIN_VALUE.toBigInteger() && it <= Long.MAX_VALUE.toBigInteger() }) "'" + e.text + "'::bigint" else e.text
        Expr.Const.Kind.BOOLEAN -> e.text!!.lowercase().let { if (it == "t" || it == "true") "true" else "false" }
        Expr.Const.Kind.NULL -> "NULL::" + typeName(want ?: Text)
        Expr.Const.Kind.STRING -> "'" + e.text!!.replace("'", "''") + "'::" + typeName(want?.takeIf { literalTyped(it) } ?: Text)
        else -> no("this kind of literal")
    }

    private fun cast(e: Expr.Cast, ctx: Ctx): String {
        val target = TypeSupport.unwrap(TypeSupport.resolve(e.type))
        val arg = e.arg
        if (arg !is Expr.Const && typeOf(arg, ctx)?.oid == target.oid && !(target is NumericType && target.precision != null)) return expr(arg, ctx, null, Prec.NONE)          // casting to the type it already has leaves no trace
        if (arg is Expr.Const && arg.kind == Expr.Const.Kind.STRING) return "'" + arg.text!!.replace("'", "''") + "'::" + typeName(target)
        if (arg is Expr.Const && arg.kind == Expr.Const.Kind.NULL) return "NULL::" + typeName(target)
        if (arg is Expr.Const && arg.kind == Expr.Const.Kind.INTEGER && !(target === Int4)) return "'" + arg.text + "'::" + typeName(target)
        val inner = expr(arg, ctx, null, Prec.NONE)
        val bare = pretty && (arg is Expr.ColumnRef || arg is Expr.Call || arg is Expr.Cast)
        return (if (bare) inner else "($inner)") + "::" + typeName(target)
    }

    private val sqlValueFunctions = mapOf("current_date" to "CURRENT_DATE", "current_time" to "CURRENT_TIME", "current_timestamp" to "CURRENT_TIMESTAMP", "localtime" to "LOCALTIME", "localtimestamp" to "LOCALTIMESTAMP",
        "current_user" to "CURRENT_USER", "session_user" to "SESSION_USER", "current_catalog" to "CURRENT_CATALOG", "current_schema" to "CURRENT_SCHEMA")

    private fun call(e: Expr.Call, ctx: Ctx): String {
        if (e.args.isEmpty() && !e.star && e.name.name in sqlValueFunctions && e.name.schema == null && e.over == null) return sqlValueFunctions.getValue(e.name.name)
        if (e.variadic || e.withinGroup || e.aggOrder.isNotEmpty() && e.over != null) no("this kind of call")
        val args = if (e.star) "*" else e.args.joinToString(", ") { expr(it, ctx, typeOf(e.args.firstOrNull { a -> a !is Expr.Const } ?: e.args.first(), ctx).takeIf { _ -> e.args.size > 1 }, Prec.NONE) }
        val sb = StringBuilder(Library.quoteIdent(e.name.name)).append('(').append(if (e.distinct) "DISTINCT " else "").append(args)
        if (e.aggOrder.isNotEmpty()) sb.append(" ORDER BY ").append(e.aggOrder.joinToString(", ") { orderItem(it, ctx, emptyList()) })
        sb.append(')')
        e.filter?.let { sb.append(" FILTER (WHERE ").append(expr(it, ctx, null, Prec.NONE)).append(')') }
        e.over?.let { w ->
            if (w.frame != null) no("a window frame")
            sb.append(" OVER (")
            val parts = ArrayList<String>()
            if (w.partitionBy.isNotEmpty()) parts += "PARTITION BY " + w.partitionBy.joinToString(", ") { expr(it, ctx, null, Prec.NONE) }
            if (w.orderBy.isNotEmpty()) parts += "ORDER BY " + w.orderBy.joinToString(", ") { orderItem(it, ctx, emptyList()) }
            sb.append(parts.joinToString(" ")).append(')')
        }
        return sb.toString()
    }

    private fun case(e: Expr.Case, ctx: Ctx): String {
        if (e.arg != null) no("a simple CASE")
        val branchType = (e.whens.map { it.second } + listOfNotNull(e.default)).firstNotNullOfOrNull { b -> if (b is Expr.Const) null else typeOf(b, ctx) }
        val sb = StringBuilder("\n        CASE")
        for ((w, t) in e.whens) sb.append("\n            WHEN ").append(expr(w, ctx, null, Prec.NONE)).append(" THEN ").append(expr(t, ctx, branchType, Prec.NONE))
        e.default?.let { sb.append("\n            ELSE ").append(expr(it, ctx, branchType, Prec.NONE)) }
        return sb.append("\n        END").toString()
    }
}
