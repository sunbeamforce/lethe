// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName

/** [hidden] columns (the duplicate of a JOIN ... USING column) are skipped by `*` and by unqualified names, but still reachable as `alias.column`. */
/** The name of the hidden column that says whether RETURNING's old or new row exists. */
internal const val OLD_NEW_PRESENT = "\$present"

internal class ScopeColumn(val qualifier: String?, val name: String, val type: PgType, val index: Int, val hidden: Boolean = false, /** `ctid`, `xmin` and the other system columns: hidden from `*` but found by name. */ val system: Boolean = false, /** The column's own collation (`COLLATE` in its definition), or `C` for a catalog column; null for the database default. */ val collation: String? = null, /** `old` and `new` in RETURNING (PostgreSQL 18): hidden from `*` and unqualified names, but `old.*` and `old.col` find them. */ val pseudo: Boolean = false)

/** The columns an expression can name: those of the FROM item (or none). Row layout is the column order. */
internal class Scope(val columns: List<ScopeColumn>, val parent: Scope? = null) {
    fun withParent(p: Scope?) = if (p == null) this else Scope(columns, p)

    /** Finds the column in this scope, or in an enclosing query's scope (returned with the number of query levels crossed). */
    fun resolveOuter(qualifier: String?, name: String): Pair<Int, ScopeColumn> {
        var level = 0; var sc: Scope? = this
        while (sc != null) {
            val hits = realFirst(sc.columns.filter { it.name == name && (if (qualifier == null) (!it.hidden || it.system) else it.qualifier == qualifier) })
            if (hits.size > 1) throw PgException(SqlState.AMBIGUOUS_COLUMN, "column reference \"$name\" is ambiguous")
            if (hits.size == 1) return level to hits[0]
            sc = sc.parent; level++
        }
        // a qualifier that names no FROM item in this query or an enclosing one is a missing table
        if (qualifier != null && generateSequence(this) { it.parent }.none { s -> s.columns.any { it.qualifier == qualifier } }) throw PgException(SqlState.UNDEFINED_TABLE, "missing FROM-clause entry for table \"$qualifier\"")
        throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${if (qualifier != null) "$qualifier." else ""}$name\" does not exist")
    }

    /** A table that happens to be called `old` or `new` wins over RETURNING's old and new images of the row. */
    private fun realFirst(hits: List<ScopeColumn>): List<ScopeColumn> = if (hits.size > 1 && hits.any { !it.pseudo }) hits.filter { !it.pseudo } else hits

    fun resolve(qualifier: String?, name: String): ScopeColumn {
        val hits = realFirst(columns.filter { it.name == name && (if (qualifier == null) (!it.hidden || it.system) else it.qualifier == qualifier) })
        return when (hits.size) {
            1 -> hits[0]
            0 -> if (qualifier != null && columns.none { it.qualifier == qualifier }) throw PgException(SqlState.UNDEFINED_TABLE, "missing FROM-clause entry for table \"$qualifier\"")
                 else throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${if (qualifier != null) "$qualifier." else ""}$name\" does not exist")
            else -> throw PgException(SqlState.AMBIGUOUS_COLUMN, "column reference \"$name\" is ambiguous")
        }
    }
    companion object { val EMPTY = Scope(emptyList()) }
}

/** Turns syntax trees into typed [Bound] expressions: resolves names, operators and functions, inserts implicit casts, infers parameter types. */
/** Post-aggregation binding state: expressions are rewritten to read the group row (group keys first, then aggregate results). */
/** A window function call found while binding the select list; its result is read from column [index] of the extended row. */
internal class WindowCall(val name: String, val args: List<Bound>, val partition: List<Bound>, val order: List<Triple<Bound, Boolean, Boolean>>, val type: PgType, val agg: AggSpec?, val frame: WFrame? = null)
/** A set-returning call in the select list; each input row yields as many output rows as the longest call returns, in lockstep. */
internal class SrfCall(val args: List<Bound>, val type: PgType, val gen: (Array<Any?>, EvalContext) -> List<Any?>)
internal class SrfContext(val inputWidth: Int) { val calls = ArrayList<SrfCall>() }

internal class WindowContext(var inputWidth: Int) { val calls = ArrayList<WindowCall>() }

/** A window function result in a grouped query: appended after the group row (whose width is only known once every aggregate has been bound). */
internal class BWindowResult(private val w: WindowContext, private val k: Int, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = row[w.inputWidth + k]
}

internal class Grouping(val inputScope: Scope, val groupExprs: List<Expr>, val groupTypes: List<PgType>) {
    val aggs = ArrayList<AggSpec>()
    /** With grouping sets: how many of [groupExprs] are real expressions (the last slot holds the set's bit mask for `GROUPING()`). */
    var setExprCount = -1
    /** The position of the grouping expression [e] stands for, or null. A name that is no input column (an output alias used in ORDER BY) is not a grouping expression. */
    fun slotOf(e: Expr): Int? = groupExprs.indexOfFirst { g -> g == e || (g is Expr.ColumnRef && e is Expr.ColumnRef && sameInputColumn(g, e)) }.takeIf { it >= 0 }
    private fun sameInputColumn(a: Expr.ColumnRef, b: Expr.ColumnRef): Boolean = try { inputScope.resolve(a.qualifier, a.name).index == inputScope.resolve(b.qualifier, b.name).index } catch (e: PgException) { false }
}

internal class Analyzer(internal val session: Session, val paramTypes: MutableMap<Int, PgType> = HashMap()) {
    /** Set while a function body is checked: a constant sequence name must exist now (the server resolves it to a regclass when it analyses the statement). */
    var strictSequences = false

    internal var grouping: Grouping? = null
    internal var windows: WindowContext? = null
    internal var srfs: SrfContext? = null

    fun bind(e: Expr, scope: Scope): Bound {
        val g = grouping
        if (g != null) {
            g.slotOf(e)?.let { return BColumn(it, g.groupTypes[it], (e as? Expr.ColumnRef)?.name ?: "?column?") }
            if (e is Expr.ColumnRef) {
                scope.resolve(e.qualifier, e.name)          // a name that does not exist is an undefined column (42703) before it is a grouping error (42803), as in the server
                throw PgException(SqlState.GROUPING_ERROR, "column \"${if (e.qualifier != null) e.qualifier + "." else ""}${e.name}\" must appear in the GROUP BY clause or be used in an aggregate function")
            }
            if (e is Expr.Call && e.over == null && (Aggregates.isAggregate(e.name.name) || e.star || e.withinGroup)) return bindAggregate(e, g)
        } else if (e is Expr.Call && e.over == null && (Aggregates.isAggregate(e.name.name) || e.star || e.withinGroup)) throw PgException(SqlState.GROUPING_ERROR, "aggregate functions are not allowed here")
        return bindPlain(e, scope)
    }

    /** Binds the call's FILTER and ORDER BY (against the rows the aggregate reads) onto [spec]. */
    private fun attachClauses(spec: AggSpec, e: Expr.Call, scope: Scope): AggSpec {
        e.filter?.let { spec.filter = boolean(bind(it, scope)) }
        if (e.aggOrder.isNotEmpty()) spec.order = e.aggOrder.map { Triple(defaultType(bind(it.expr, scope)), it.descending, it.nullsFirst ?: it.descending) }
        return spec
    }

    /** A call of a user-defined function, if the name is one (a name with no such function falls through to the built-ins). */
    private fun userCall(e: Expr.Call, scope: Scope): Bound? {
        val sess = PlScopes.session.get() ?: return null
        val cands = sess.db.functionsNamed(e.name.schema ?: "public", e.name.name).ifEmpty { return null }
        if (e.args.any { it is Expr.NamedArg }) return namedUserCall(e, cands, scope)
        val args = e.args.map { bind(it, scope) }
        val (fn, bound) = UserFunctions.resolve(this, cands, args, e.variadic) ?: return null
        return UserFunctions.call(fn, bound)
    }

    /** A call with `name => value` arguments: each candidate takes the positional ones first, then the named ones by parameter name; the rest must have defaults. */
    private fun namedUserCall(e: Expr.Call, cands: List<UserFunction>, scope: Scope): Bound? {
        val firstNamed = e.args.indexOfFirst { it is Expr.NamedArg }
        if (e.args.drop(firstNamed).any { it !is Expr.NamedArg }) throw PgException(SqlState.SYNTAX_ERROR, "positional argument cannot follow named argument")
        val positional = e.args.take(firstNamed).map { bind(it, scope) }
        val named = e.args.drop(firstNamed).map { it as Expr.NamedArg }
        val boundNamed = named.associate { it.name to bind(it.value, scope) }
        for (fn in cands) {
            val ins = fn.inputParams
            if (positional.size > ins.size || boundNamed.keys.any { n -> ins.none { it.name == n } }) continue
            val slots = arrayOfNulls<Bound>(ins.size)
            positional.forEachIndexed { i, b -> slots[i] = b }
            for ((n, b) in boundNamed) {
                val i = ins.indexOfFirst { it.name == n }
                if (slots[i] != null) throw PgException(SqlState.SYNTAX_ERROR, "argument name \"$n\" used more than once")
                slots[i] = b
            }
            val full = ins.mapIndexed { i, p -> slots[i] ?: (p.default?.let { bind(it, Scope.EMPTY) } ?: return@mapIndexed null) }
            if (full.any { it == null }) continue
            val (f, bound) = UserFunctions.resolve(this, listOf(fn), full.map { it!! }) ?: continue
            return UserFunctions.call(f, bound)
        }
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name}(${(positional.map { TypeSupport.display(it.type) } + named.map { it.name + " => " + TypeSupport.display(boundNamed.getValue(it.name).type) }).joinToString(", ")}) does not exist")
    }

    /** Built-in functions that accept named arguments, with their parameter names and the default of each missing one. */
    private val namedBuiltins = mapOf("make_interval" to listOf("years", "months", "weeks", "days", "hours", "mins", "secs"))

    private fun positionalFromNamed(e: Expr.Call): Expr.Call {
        val names = namedBuiltins.getValue(e.name.name)
        val firstNamed = e.args.indexOfFirst { it is Expr.NamedArg }
        val slots = arrayOfNulls<Expr>(names.size)
        e.args.take(firstNamed).forEachIndexed { i, x -> slots[i] = x }
        for (x in e.args.drop(firstNamed)) {
            val n = x as? Expr.NamedArg ?: throw PgException(SqlState.SYNTAX_ERROR, "positional argument cannot follow named argument")
            val i = names.indexOf(n.name)
            if (i < 0) throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name}(${n.name} => ...) does not exist")
            if (slots[i] != null) throw PgException(SqlState.SYNTAX_ERROR, "argument name \"${n.name}\" used more than once")
            slots[i] = n.value
        }
        return e.copy(args = slots.map { it ?: Expr.Const(Expr.Const.Kind.INTEGER, "0") })
    }

    /** The row of the FROM item named [qualifier] as one value: found in this query's scope or an enclosing one. */
    private fun wholeRow(qualifier: String, scope: Scope): Bound? {
        var level = 0; var sc: Scope? = scope
        while (sc != null) {
            val all = sc.columns.filter { it.qualifier == qualifier && (!it.hidden || it.pseudo) }
            val cols = all.filter { it.name != OLD_NEW_PRESENT }
            val flag = all.firstOrNull { it.name == OLD_NEW_PRESENT }          // RETURNING's old row of an INSERT and new row of a DELETE do not exist: the whole row is NULL
            if (cols.isNotEmpty()) {
                val parts = (cols + listOfNotNull(flag)).map { c -> if (level == 0) BColumn(c.index, c.type, c.name) as Bound else BOuterColumn(level, c.index, c.type) }
                return BCall(RecordType(cols.map { it.name to it.type }), parts, false, "wholerow") { v, _ -> if (flag != null && v.last() != true) null else v.take(cols.size) }
            }
            sc = sc.parent; level++
        }
        return null
    }

    private fun bindAggregate(e: Expr.Call, g: Grouping): Bound {
        grouping = null
        val spec = try {
            if (e.withinGroup) attachClauses(StatAggregates.resolveOrdered(this, e.name.name, e.args.map { bind(it, g.inputScope) }, e.aggOrder.map { defaultType(bind(it.expr, g.inputScope)) }, e.distinct), e, g.inputScope)
            else attachClauses(Aggregates.resolve(this, e.name.name, e.args.map { bind(it, g.inputScope) }, e.star, e.distinct), e, g.inputScope)
        } finally { grouping = g }
        g.aggs += spec
        return BColumn(g.groupExprs.size + g.aggs.size - 1, spec.type, e.name.name)
    }

    private fun bindPlain(e: Expr, scope: Scope): Bound = when (e) {

        is Expr.Const -> constant(e)
        is Expr.Param -> PlScopes.current.get()?.parameter(e.number) ?: BParam(e.number, paramTypes[e.number] ?: UnknownType).also { if (e.number !in paramTypes) paramTypes[e.number] = UnknownType }
        is Expr.ColumnRef -> try { scope.resolveOuter(e.qualifier, e.name).let { (lvl, c) -> if (lvl == 0) BColumn(c.index, c.type, c.name, c.collation) else BOuterColumn(lvl, c.index, c.type) } }
            catch (ex: PgException) { if (ex.sqlState == SqlState.UNDEFINED_COLUMN || ex.sqlState == SqlState.UNDEFINED_TABLE) PlScopes.current.get()?.lookup(e.qualifier, e.name) ?: (if (e.qualifier == null) wholeRow(e.name, scope) else null) ?: throw ex else throw ex }
        is Expr.Cast -> cast(bind(e.arg, scope), TypeSupport.resolve(e.type)).let { c -> if (e.type.mods.size == 1 && e.type.name in timePrecisionTypes && !e.type.isArray) roundPrecision(c, e.type.mods[0]) else c }
        is Expr.And -> BAnd(e.args.map { boolean(bind(it, scope)) })
        is Expr.Or -> BOr(e.args.map { boolean(bind(it, scope)) })
        is Expr.Not -> BNot(boolean(bind(e.arg, scope)))
        is Expr.IsNull -> bind(e.arg, scope).let { x -> if (x.type is RecordType) BRecordNull(x, e.negated) else BIsNull(x, e.negated) }
        is Expr.Collate -> {
            val x = bind(e.arg, scope)
            if (x.type !== UnknownType && !TypeSupport.isTextLike(x.type)) throw PgException(SqlState.DATATYPE_MISMATCH, "collations are not supported by type ${TypeSupport.display(x.type)}")
            if (Collations.canonical(e.collation) == null) throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${e.collation}\" for encoding \"UTF8\" does not exist")
            BCollate(coerce(x, Text), e.collation)
        }
        is Expr.RowCtor -> Rows.construct(this, e.args.map { bind(it, scope) })
        is Expr.GroupingSets -> throw PgException(SqlState.SYNTAX_ERROR, "ROLLUP, CUBE and GROUPING SETS are only allowed in GROUP BY")
        is Expr.GroupingFn -> {
            val g = grouping ?: throw PgException(SqlState.GROUPING_ERROR, "grouping operations are not allowed in this context")
            if (g.setExprCount < 0) { for (x in e.args) g.slotOf(x) ?: throw PgException(SqlState.GROUPING_ERROR, "arguments to GROUPING must be grouping expressions of the associated query level"); BConst(0, Int4) }
            else {
                val slots = e.args.map { x -> g.slotOf(x)?.takeIf { it < g.setExprCount } ?: throw PgException(SqlState.GROUPING_ERROR, "arguments to GROUPING must be grouping expressions of the associated query level") }
                val mask = BColumn(g.groupExprs.size - 1, Int4, "grouping")
                val total = g.setExprCount
                BCall(Int4, listOf(mask), true, "grouping") { v, _ ->
                    val m = (v[0] as Number).toLong(); var r = 0
                    for (s in slots) r = (r shl 1) or (((m shr s) and 1L).toInt())
                    r
                }.also { total.hashCode() }
            }
        }
        is Expr.WholeRow -> wholeRow(e.qualifier, scope) ?: throw PgException(SqlState.UNDEFINED_TABLE, "missing FROM-clause entry for table \"${e.qualifier}\"")
        is Expr.FieldStar -> throw PgException(SqlState.SYNTAX_ERROR, "(expression).* is only allowed in a select list")
        is Expr.Unary -> when (e.op) {
            "@" -> bind(Expr.Call(QName(null, "abs"), listOf(e.arg)), scope)
            "|/" -> bind(Expr.Call(QName(null, "sqrt"), listOf(e.arg)), scope)
            "||/" -> bind(Expr.Call(QName(null, "cbrt"), listOf(e.arg)), scope)
            else -> unary(e.op, bind(e.arg, scope))
        }
        is Expr.Binary -> if (e.op in rowOps && (e.left is Expr.RowCtor || e.right is Expr.RowCtor)) { rowContext++; try { binary(e.op, bind(e.left, scope), bind(e.right, scope)) } finally { rowContext-- } } else if (e.op in arrayOps && (bind(e.left, scope).type is ArrayType || bind(e.right, scope).type is ArrayType) && !Ltrees.ownsArrayOperator(e.op, bind(e.left, scope).type, bind(e.right, scope).type)) ArrayFunctions.binary(this, e.op, bind(e.left, scope), bind(e.right, scope)) ?: binary(e.op, bind(e.left, scope), bind(e.right, scope)) else if (e.op == "^") bind(Expr.Call(QName(null, "power"), listOf(e.left, e.right)), scope) else if (e.op == "^@") bind(Expr.Call(QName(null, "starts_with"), listOf(e.left, e.right)), scope) else binary(e.op, bind(e.left, scope), bind(e.right, scope))
        is Expr.In -> inList(bind(e.arg, scope), e.values.map { bind(it, scope) }, e.negated)
        is Expr.Like -> like(bind(e.arg, scope), bind(e.pattern, scope), e.caseInsensitive, e.negated)
        is Expr.Coalesce -> coalesce(e.args.map { bind(it, scope) })
        is Expr.Case -> case(e, scope)
        is Expr.Subscript -> {
            val arr = bind(e.arg, scope)
            GeometryFunctions.subscript(this, arr, e, scope)?.let { return it }
            val at = arr.type as? ArrayType ?: throw PgException(SqlState.DATATYPE_MISMATCH, "cannot subscript type ${TypeSupport.display(arr.type)} because it does not support subscripting")
            val slice = e.subs.any { it.slice }
            // the bounds are evaluated in order; a missing bound is passed as a null with its "given" flag false
            val bounds = e.subs.flatMap { s -> listOf(s.lower?.let { coerce(bind(it, scope), Int4) } ?: BConst(null, Int4), s.upper?.let { coerce(bind(it, scope), Int4) } ?: BConst(null, Int4)) }
            fold(BCall(if (slice) (if (arr.type is VectorType) ArrayType(at.element) else arr.type) else at.element, listOf(arr) + bounds, false, "subscript") { v, _ ->
                if (v[0] == null) return@BCall null
                val subs = e.subs.mapIndexed { i, s -> ArrayFunctions.SubValue(v[1 + 2 * i] as Int?, v[2 + 2 * i] as Int?, s.slice, s.lower != null, s.upper != null) }
                @Suppress("UNCHECKED_CAST") ArrayFunctions.subscript(v[0] as List<Any?>, subs)
            })
        }
        is Expr.FieldSelect -> {
            val b = bind(e.arg, scope)
            // attribute notation on a value that is not a row: `(x).name` is the call `name(x)`
            if (b.type !is RecordType && b.type !== UnknownType) return bind(Expr.Call(QName(null, e.field), listOf(e.arg)), scope)
            val rt = b.type as? RecordType ?: throw PgException(SqlState.DATATYPE_MISMATCH, "could not identify column \"${e.field}\" in record data type")
            val i = rt.fields.indexOfFirst { it.first == e.field }.also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "could not identify column \"${e.field}\" in record data type") }
            BFieldSelect(b, i, rt.fields[i].second)
        }
        is Expr.ArrayLiteral -> {
            val els = e.elements.map { bind(it, scope) }
            var common: PgType = UnknownType
            for (x in els) if (x.type !== UnknownType) common = TypeSupport.commonType(common, x.type) ?: throw PgException(SqlState.DATATYPE_MISMATCH, "ARRAY types ${TypeSupport.display(common)} and ${TypeSupport.display(x.type)} cannot be matched")
            if (common === UnknownType) common = Text
            val co = els.map { coerce(it, common) }
            if (common is ArrayType) {
                // an array of arrays is one array with one more dimension; the parts must have the same shape
                return fold(BCall(common, co, false, "array") { v, _ ->
                    @Suppress("UNCHECKED_CAST") ArrayFunctions.stack(v.map { it as List<Any?>? }, "null array element is not allowed in a multidimensional array", "multidimensional arrays must have array expressions with matching dimensions")
                })
            }
            fold(BCall(ArrayType(common), co, false, "array") { v, _ -> v.toList() })
        }
        is Expr.AnyAll -> {
            val l = bind(e.left, scope); var arr = bind(e.array, scope)
            if (arr.type === UnknownType) arr = coerce(arr, ArrayType(if (l.type === UnknownType) Text else l.type))
            val at = arr.type as? ArrayType ?: throw PgException("42809", "op ANY/ALL (array) requires array on right side")
            val common = TypeSupport.commonType(l.type, at.element) ?: noOperator(e.op, l.type, at.element)
            BAnyAll(coerce(l, if (common === UnknownType) Text else common), arr, e.op, e.all, at.element, if (common === UnknownType) Text else common)
        }
        is Expr.Distinct -> if (e.left is Expr.RowCtor && e.right is Expr.RowCtor) Rows.compare(this, if (e.negated) "is not distinct" else "is distinct", Rows.elements(bind(e.left, scope)), Rows.elements(bind(e.right, scope))) else { val c = TypeSupport.commonType(bind(e.left, scope).type, bind(e.right, scope).type) ?: noOperator("IS DISTINCT FROM", bind(e.left, scope).type, bind(e.right, scope).type); val t = if (c === UnknownType) Text else c; BDistinct(coerce(bind(e.left, scope), t), coerce(bind(e.right, scope), t), e.negated) }
        is Expr.BoolTest -> BBoolTest(boolean(bind(e.arg, scope)), e.value, e.negated)
        is Expr.SubQuery -> subquery(e, scope)
        is Expr.NamedArg -> throw PgException(SqlState.SYNTAX_ERROR, "named argument \"${e.name}\" is only allowed in a function call")
        is Expr.Call -> if (e.args.any { it is Expr.NamedArg } && e.name.name in namedBuiltins && PlScopes.session.get()?.db?.functionsNamed(e.name.schema ?: "public", e.name.name).isNullOrEmpty()) bind(positionalFromNamed(e), scope) else if (e.over != null) windowCall(e, scope) else if (srfs != null && (e.name.name in srfNames || Queries.isUserSrf(e))) srfCall(e, scope) else userCall(e, scope) ?: Functions.call(this, e.name.name, e.args.map { bind(it, scope) }, e)
        Expr.Default -> throw PgException(SqlState.SYNTAX_ERROR, "DEFAULT is not allowed in this context")
    }

    // ---- literals and coercion ---------------------------------------------------------------------------------------------------------

    private fun constant(c: Expr.Const): Bound = when (c.kind) {
        Expr.Const.Kind.NULL -> BConst(null, UnknownType)
        Expr.Const.Kind.BOOLEAN -> BConst(c.text == "true", Bool)
        Expr.Const.Kind.STRING -> BConst(c.text, UnknownType)
        Expr.Const.Kind.BITSTRING -> BConst(PgBits.parseLiteral(c.text!!), BitTypes.Bit)
        Expr.Const.Kind.INTEGER -> {
            val v = c.text!!.toLong()
            if (v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) BConst(v.toInt(), Int4) else BConst(v, Int8)
        }
        Expr.Const.Kind.NUMERIC -> {
            val t = c.text!!
            // digits only and within bigint: Postgres types it bigint (the grammar hands integers beyond int4 over as "float" constants); larger or decimal is numeric
            val asLong = if (t.all { it.isDigit() }) t.toLongOrNull() else null
            if (asLong != null) return BConst(asLong, Int8)
            BConst(NumericType.parseText(t), NumericType.UNCONSTRAINED)
        }
    }

    /** Set while the RETURNING list of a MERGE is bound: where `merge_action()` finds the action of the row being returned. */
    var mergeAction: Array<String?>? = null

    /**
     * Wraps [b] so it has [target] type: folds literals, fixes parameter types, inserts a cast when one is allowed, otherwise raises 42804.
     * [deferDomainChecks]: the value is assigned to a table column of a domain type and the row is validated afterwards, in column order, by `insertRow` (PostgreSQL
     * evaluates the domain constraints of a row in column order, not "supplied columns first"), so the cast must not run the checks on its own.
     */
    fun coerce(b: Bound, target: PgType, assignment: Boolean = false, what: String? = null, deferDomainChecks: Boolean = false): Bound {
        if (deferDomainChecks && target is DomainType) return coerce(b, target.base, assignment, what)
        val from = b.type
        if (from is RecordType && target is RecordType && from !== target) return coerceRecord(b, from, target, assignment)
        if (from === target || (from::class == target::class && target !is LimitedText && target !is NumericType && target !is RangeType && target !is MultiRangeType && target !is BitType && target !is VarbitType && !(from is ArrayType && target is ArrayType && !sameElementType(from, target)))) return b
        if (b is BConst && b.value == null) return BConst(null, target)
        if (b is BConst && from === UnknownType && (target === Timestamptz || target === TimeTz || (target is RangeType && target.subtype === Timestamptz))) return BCast(b, UnknownType, target, assignment)
        if (b is BConst && from === UnknownType) return BConst(BCast.convert(b.value!!, UnknownType, target, assignment, session), target)
        if (b is BParam && from === UnknownType) { paramTypes[b.number] = target; return BParam(b.number, target) }
        PlScopes.session.get()?.casts?.find(from, target)?.let { uc ->          // once a cast covers the pair, only its context decides
            if (uc.context == 'i' || (assignment && uc.context == 'a')) return PlScopes.session.get()!!.casts.bind(this, uc, b, false)
            throw PgException(SqlState.DATATYPE_MISMATCH, if (what != null) "$what is of type ${TypeSupport.display(target)} but expression is of type ${TypeSupport.display(from)}" else "expression is of type ${TypeSupport.display(from)} but should be ${TypeSupport.display(target)}")
        }
        val ok = if (assignment) TypeSupport.assignable(from, target) else TypeSupport.implicitlyCastable(from, target)
        if (!ok) throw PgException(SqlState.DATATYPE_MISMATCH, if (what != null) "$what is of type ${TypeSupport.display(target)} but expression is of type ${TypeSupport.display(from)}" else "expression is of type ${TypeSupport.display(from)} but should be ${TypeSupport.display(target)}")
        val cast = BCast(b, from, target, assignment)
        return if (b is BConst && !sessionDependent(from, target)) BConst(cast.eval(emptyArray(), EvalContext(emptyArray(), NoEnv)), target) else cast
    }

    /** Collations that exist; text sorts bytewise (the C collation) whichever is named. */
    private val knownCollations get() = KNOWN_COLLATIONS

    private val arrayOps = setOf("@>", "<@", "&&", "||")
    /** Greater than zero while binding the operands of a comparison with a row constructor, where a multi-column subquery is allowed. */
    private var rowContext = 0

    private val rowOps = setOf("=", "<>", "!=", "<", "<=", ">", ">=")

    /** Comparison of composite values (not row constructors): field by field, a NULL field equal to another NULL, as `record_eq` does. */
    private fun recordCompare(op: String, l0: Bound, r0: Bound): Bound {
        val lt = l0.type as? RecordType; val rt = r0.type as? RecordType
        if (lt == null || rt == null) noOperator(op, l0.type, r0.type)
        if (lt.fields.size != rt.fields.size) throw PgException(SqlState.DATATYPE_MISMATCH, "cannot compare dissimilar column types ${TypeSupport.display(lt)} and ${TypeSupport.display(rt)}")
        for (i in lt.fields.indices) if (lt.fields[i].second.oid != rt.fields[i].second.oid) throw PgException(SqlState.DATATYPE_MISMATCH, "cannot compare dissimilar column types ${TypeSupport.display(lt.fields[i].second)} and ${TypeSupport.display(rt.fields[i].second)} at record column ${i + 1}")
        return BCall(Bool, listOf(l0, r0), true, op) { v, _ ->
            val c = TypeSupport.compare(v[0]!!, v[1]!!)
            when (op) { "=" -> c == 0; "<>", "!=" -> c != 0; "<" -> c < 0; "<=" -> c <= 0; ">" -> c > 0; else -> c >= 0 }
        }
    }

    private val timePrecisionTypes = setOf("timestamp", "timestamptz", "time", "timetz")

    /** `timestamp(p)`, `timestamptz(p)`, `time(p)`: the value is rounded to p fractional digits (half away from zero, as the server does). */
    private fun roundPrecision(b: Bound, p: Int): Bound {
        if (p !in 0..6) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "${TypeSupport.display(b.type)}($p) precision must be between 0 and 6")
        if (p == 6) return b
        val scale = Math.pow(10.0, (6 - p).toDouble()).toLong(); val half = scale / 2
        fun r(t: Long) = if (t >= 0) (t + half) / scale * scale else (t - half) / scale * scale
        return when (b.type) {
            Timestamp, Timestamptz -> fold(BCall(b.type, listOf(b), true, "round") { v, _ -> (v[0] as PgTimestamp).let { if (it == PgTimestamp.INFINITY || it == PgTimestamp.NEG_INFINITY) it else PgTimestamp(r(it.micros)) } })
            TimeTz -> fold(BCall(TimeTz, listOf(b), true, "round") { v, _ -> (v[0] as PgTimeTz).let { PgTimeTz(minOf(r(it.micros), Temporal.USECS_PER_DAY), it.offset) } })
            Time -> fold(BCall(Time, listOf(b), true, "round") { v, _ -> PgTime(minOf(r((v[0] as PgTime).micros), Temporal.USECS_PER_DAY)) })
            else -> b
        }
    }

    /** A row converted to a composite type: the fields are converted one by one (a row constructor converts its own parts, so untyped literals take the field's type). */
    private fun sameElementType(a: ArrayType, b: ArrayType): Boolean = a.element === b.element || (a.element::class == b.element::class && a.element !is LimitedText && a.element !is NumericType && a.element.oid == b.element.oid)

    private fun coerceRecord(b: Bound, from: RecordType, target: RecordType, assignment: Boolean): Bound {
        if (target.typeName == null && target.fields.isEmpty()) return b          // the pseudo-type record: any row is one
        if (from.fields.size != target.fields.size) throw PgException(SqlState.DATATYPE_MISMATCH, "cannot cast type ${TypeSupport.display(from)} to ${TypeSupport.display(target)}").withDetail("Input has ${if (from.fields.size < target.fields.size) "too few" else "too many"} columns.")
        if (Rows.isRow(b)) {
            val els = Rows.elements(b).mapIndexed { i, e -> coerce(e, target.fields[i].second, assignment = assignment) }
            return BCall(target, els, false, "row") { v, _ -> v.toList() }
        }
        if (from.fields.indices.all { from.fields[it].second.oid == target.fields[it].second.oid && from.fields[it].second::class == target.fields[it].second::class }) return BCall(target, listOf(b), true, "rowcast") { v, _ -> v[0] }
        return BCall(target, listOf(b), true, "rowcast") { v, c -> (v[0] as List<*>).mapIndexed { i, x -> x?.let { BCast.convert(it, from.fields[i].second, target.fields[i].second, assignment, c.env.session) } } }
    }

    internal fun castExplicit(b: Bound, target: PgType): Bound = cast(b, target)

    /** The operator [op] applied to two bound operands (what `a op b` binds to). */
    internal fun binaryOp(op: String, l: Bound, r: Bound): Bound = binary(op, l, r)

    internal fun cast(b: Bound, target: PgType): Bound {
        // `::record` and `::record[]` only forget the name of a row type: the value keeps the shape it has, so it can still be printed
        fun plainRecord(t: PgType?) = t is RecordType && t.typeName == null && t.fields.isEmpty()
        if (plainRecord(target) && b.type is RecordType) return b
        if (target is ArrayType && plainRecord(target.element) && (b.type as? ArrayType)?.element is RecordType) return b
        if (b.type is RecordType && target is RecordType && b.type !== target) return coerceRecord(b, b.type as RecordType, target, false)
        if (target is DomainType) return BDomainCheck(cast(b, target.base), target)          // casting to a domain casts to its base type, then runs the domain's checks
        val from = b.type
        if (b is BConst && b.value == null) return BConst(null, target)
        if (b is BParam && from === UnknownType) { paramTypes[b.number] = target; return BParam(b.number, target) }
        if (from === target) return b
        if (from === RegClass && TypeSupport.isTextLike(target)) return coerce(shown(b), target)
        PlScopes.session.get()?.casts?.find(from, target)?.let { return it.let { uc -> PlScopes.session.get()!!.casts.bind(this, uc, b, true) } }          // a cast made with CREATE CAST wins over the built-in conversion
        val c = BCast(b, from, target)
        return if (b is BConst && !sessionDependent(from, target)) BConst(c.eval(emptyArray(), EvalContext(emptyArray(), NoEnv)), target) else c
    }

    fun boolean(b: Bound): Bound = coerce(b, Bool).also { if (it.type !== Bool) throw PgException(SqlState.DATATYPE_MISMATCH, "argument of WHERE must be type boolean, not type ${TypeSupport.display(b.type)}") }

    /** The type an expression has once nothing else constrains it: unknown literals become text. */
    /** A regclass shown in a result is the relation's name, as PostgreSQL prints it; the value inside expressions stays the oid. */
    fun shown(b: Bound): Bound = if (b.type === RegClass) BCall(Text, listOf(b), true, "regclass_name") { v, c -> c.env.relationDisplay(v[0] as Long) } else b

    fun defaultType(b: Bound): Bound = if (b.type === UnknownType) coerce(b, Text).let { if (it is BConst) BConst(it.value, Text, untyped = true) else it } else b

    // ---- operators ---------------------------------------------------------------------------------------------------------------------

    private fun noOperator(op: String, l: PgType, r: PgType?): Nothing {
        // two untyped literals fit several arithmetic operators equally well: PostgreSQL calls that ambiguous, not missing
        if (l === UnknownType && r === UnknownType && op in setOf("+", "-", "*", "/", "%", "^")) throw PgException("42725", "operator is not unique: unknown $op unknown").also { it.hint = "Could not choose a best candidate operator. You might need to add explicit type casts." }
        noOperator0(op, l, r)
    }
    private fun noOperator0(op: String, l: PgType, r: PgType?): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, if (r == null) "operator does not exist: $op ${TypeSupport.display(l)}" else "operator does not exist: ${TypeSupport.display(l)} $op ${TypeSupport.display(r)}")

    private fun unary(op0: String, a: Bound): Bound {
        var op = op0
        if (op.startsWith("\u0001")) {
            val (schema, bare) = op.substring(1).split("\u0001").let { it[0] to it[1] }
            if (schema != "pg_catalog") { userOperator(op, null, a)?.let { return it }; noOperator0("$schema.$bare", a.type, null) }
            op = bare
        } else userOperator(op, null, a)?.let { return it }
        TextSearchSql.unary(this, op, a)?.let { return it }
        val x = if (a.type === UnknownType) coerce(a, Int4.takeIf { false } ?: NumericType.UNCONSTRAINED) else a
        if (x.type === Interval && op == "-") return fold(BCall(Interval, listOf(x), true, "-") { v, _ -> (v[0] as PgInterval).let { PgInterval(-it.months, -it.days, -it.micros) } })
        if (op == "~") NetworkFunctions.unaryNot(this, x)?.let { return it }
        if (op == "~") BitFunctions.unaryNot(this, x)?.let { return it }
        if (!TypeSupport.isNumberLike(x.type)) noOperator(op, x.type, null)
        return when (op) {
            "-" -> fold(BCall(x.type, listOf(x), true, "-") { v, _ -> Arithmetic.neg(x.type, v[0]!!) })
            "+" -> x
            else -> if (op in postgresOperators) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "operator $op is not supported yet") else noOperator(op, a.type, null)
        }
    }

    /** The call of a user-defined operator (`CREATE OPERATOR`) that [op] means for these operands, or null. */
    private fun userOperator(op: String, l: Bound?, r: Bound): Bound? = PlScopes.session.get()?.operators?.bind(this, op, l, r)

    /** The operators PostgreSQL has built in, by name: an operator outside this list that nothing defines does not exist (42883), one in it that Lethe lacks is not supported yet (0A000). */
    private val postgresOperators = setOf("+", "-", "*", "/", "%", "^", "|/", "||/", "@", "&", "|", "#", "~", "<<", ">>", "=", "<>", "!=", "<", ">", "<=", ">=", "||", "@>", "<@", "&&", "<->", "->", "->>", "#>", "#>>", "?", "?|", "?&",
        "@?", "@@", "-|-", "&<", "&>", "<<|", "|>>", "&<|", "|&>", "<^", ">^", "?#", "?-", "?|", "?-|", "?||", "~=", "@@@", "<%", "%>", "<<%", "%>>", "~*", "!~", "!~*", "~~", "~~*", "!~~", "!~~*", "#-", "<<=", ">>=", "~<~", "~>~", "~<=~", "~>=~", "^@", "<->>", "<<->", "<<->>", "&&&", "!!")

    internal fun binary(op0: String, l0: Bound, r0: Bound): Bound {
        var op = op0
        if (op.startsWith("\u0001")) {          // OPERATOR(schema.op): a user operator of that schema, or for pg_catalog a built-in one
            val (schema, bare) = op.substring(1).split("\u0001").let { it[0] to it[1] }
            if (schema != "pg_catalog") { userOperator(op, l0, r0)?.let { return it }; noOperator0("$schema.$bare", l0.type, r0.type) }
            if (bare !in postgresOperators) noOperator0("pg_catalog.$bare", l0.type, r0.type)
            op = bare
        } else userOperator(op, l0, r0)?.let { return it }
        Ltrees.binary(this, op, l0, r0)?.let { return it }
        BitFunctions.binary(this, op, l0, r0)?.let { return it }
        TimeTzFunctions.binary(this, op, l0, r0)?.let { return it }
        MoneyFunctions.binary(this, op, l0, r0)?.let { return it }
        XidFunctions.binary(this, op, l0, r0)?.let { return it }
        GeometryFunctions.binary(this, op, l0, r0)?.let { return it }
        NetworkFunctions.binary(this, op, l0, r0)?.let { return it }
        RangeFunctions.binary(this, op, l0, r0)?.let { return it }
        if (op in rowOps && (Rows.isRow(l0) || l0 is BRowSubquery) && (Rows.isRow(r0) || r0 is BRowSubquery)) return Rows.compare(this, op, Rows.fields(l0), Rows.fields(r0))
        if (op in rowOps && (l0.type is RecordType || r0.type is RecordType)) return recordCompare(op, l0, r0)
        Trigrams.binary(this, op, l0, r0)?.let { return it }
        Hstores.binary(this, op, l0, r0)?.let { return it }
        if (TextSearchSql.handlesBinary(op, l0.type, r0.type)) return TextSearchSql.binary(this, op, l0, r0)
        if (JsonOps.handlesBinary(op, l0.type, r0.type)) return JsonOps.binary(this, op, l0, r0)
        when (op) {
            "+", "-", "*", "/", "%" -> {
                temporalBinary(op, l0, r0)?.let { return it }
                val common = TypeSupport.commonType(l0.type, r0.type)
                if (common == null || !TypeSupport.isNumberLike(common)) {
                    noOperator(op, l0.type, r0.type)
                }
                val l = coerce(l0, common); val r = coerce(r0, common)
                return fold(BCall(common, listOf(l, r), true, op) { v, _ ->
                    when (op) { "+" -> Arithmetic.add(common, v[0]!!, v[1]!!); "-" -> Arithmetic.sub(common, v[0]!!, v[1]!!); "*" -> Arithmetic.mul(common, v[0]!!, v[1]!!); "/" -> Arithmetic.div(common, v[0]!!, v[1]!!); else -> Arithmetic.mod(common, v[0]!!, v[1]!!) }
                })
            }
            "=", "<>", "!=", "<", ">", "<=", ">=" -> {
                val common = TypeSupport.commonType(l0.type, r0.type) ?: noOperator(op, l0.type, r0.type)
                if (common is ArrayType && (common.element as? RecordType)?.let { it.typeName == null } == true)          // arrays of anonymous records have no comparison operators
                    throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify ${if (op == "=" || op == "<>" || op == "!=") "an equality operator" else "a comparison function"} for type record")
                if (common === Xml || common is SnapshotType || (common === Xid && op != "=" && op != "<>" && op != "!=")) noOperator(op, l0.type, r0.type)
                val l = coerce(l0, common); val r = coerce(r0, common)
                val coll = collationOf(l0, r0)          // an explicit COLLATE, else a column's own, or C for names; null is the database default
                return fold(BCall(Bool, listOf(l, r), true, op) { v, _ ->
                    val c = TypeSupport.compare(v[0]!!, v[1]!!, coll)
                    when (op) { "=" -> c == 0; "<>", "!=" -> c != 0; "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; else -> c >= 0 }
                })
            }
            "&", "|", "#", "<<", ">>" -> {
                val common = TypeSupport.commonType(l0.type, r0.type)
                if (op == "<<" || op == ">>") {
                    val l = if (l0.type === UnknownType) coerce(l0, Int4) else l0
                    if (!TypeSupport.isInteger(l.type)) noOperator(op, l0.type, r0.type)
                    val sh = coerce(r0, Int4)
                    return fold(BCall(l.type, listOf(l, sh), true, op) { v, _ -> val n = v[1] as Int
                        when (val x = v[0]) { is Short -> (if (op == "<<") x.toInt() shl n else x.toInt() shr n).toShort(); is Int -> if (op == "<<") x shl n else x shr n; else -> if (op == "<<") (x as Long) shl n else (x as Long) shr n } })
                }
                if (common == null || !TypeSupport.isInteger(common)) noOperator(op, l0.type, r0.type)
                val l = coerce(l0, common); val r = coerce(r0, common)
                return fold(BCall(common, listOf(l, r), true, op) { v, _ ->
                    when (common) {
                        Int2 -> { val x = (v[0] as Short).toInt(); val y = (v[1] as Short).toInt(); (when (op) { "&" -> x and y; "|" -> x or y; else -> x xor y }).toShort() }
                        Int4 -> { val x = v[0] as Int; val y = v[1] as Int; when (op) { "&" -> x and y; "|" -> x or y; else -> x xor y } }
                        else -> { val x = v[0] as Long; val y = v[1] as Long; when (op) { "&" -> x and y; "|" -> x or y; else -> x xor y } }
                    }
                })
            }
            "~", "~*", "!~", "!~*" -> {
                if (!(TypeSupport.isTextLike(l0.type) || l0.type === UnknownType) || !(TypeSupport.isTextLike(r0.type) || r0.type === UnknownType)) noOperator(op, l0.type, r0.type)
                val l = coerce(l0, Text); val r = coerce(r0, Text)
                val ci = op.endsWith("*") || l0.type === Citext || r0.type === Citext; val neg = op.startsWith("!")
                return fold(BCall(Bool, listOf(l, r), true, op) { v, _ -> Regex.matches(v[0] as String, v[1] as String, ci) != neg })
            }
            "~~", "~~*", "!~~", "!~~*" -> return like(l0, r0, op.endsWith("*"), op.startsWith("!"))
            "||" -> {
                val lt = l0.type; val rt = r0.type
                if ((lt === Bytea && (rt === Bytea || rt === UnknownType)) || (rt === Bytea && lt === UnknownType))
                    return fold(BCall(Bytea, listOf(coerce(l0, Bytea), coerce(r0, Bytea)), true, op) { v, _ -> (v[0] as ByteArray) + (v[1] as ByteArray) })
                if (!(TypeSupport.isTextLike(lt) || TypeSupport.isTextLike(rt) || lt === UnknownType || rt === UnknownType)) noOperator(op, lt, rt)
                // text || anything (not an array) converts the other side with its output function
                val sess = PlScopes.session.get()
                // a user cast to text (CREATE CAST) is what `text || anything` converts with; an implicit one makes `unknown || integer` ambiguous, as it is in the server
                if (sess != null && ((lt === UnknownType && sess.casts.find(rt, Text)?.context == 'i') || (rt === UnknownType && sess.casts.find(lt, Text)?.context == 'i')))
                    throw PgException("42725", "operator is not unique: ${TypeSupport.display(lt)} || ${TypeSupport.display(rt)}").also { it.hint = "Could not choose a best candidate operator. You might need to add explicit type casts." }
                fun asText(b: Bound): Bound = if (b.type is ArrayType) noOperator(op, lt, rt) else if (TypeSupport.isTextLike(b.type) || b.type === UnknownType) coerce(b, Text) else sess?.casts?.find(b.type, Text)?.let { sess.casts.bind(this, it, b, true) } ?: BCast(b, b.type, Text)
                val l = asText(l0); val r = asText(r0)
                return fold(BCall(Text, listOf(l, r), true, op) { v, _ -> (v[0] as String) + (v[1] as String) })
            }
            else -> if (op in postgresOperators) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "operator $op is not supported yet") else noOperator(op, l0.type, r0.type)
        }
    }

    private val srfNames = setOf("generate_series", "unnest", "_pg_expandarray", "pg_listening_channels", "pg_partition_ancestors", "regexp_matches", "regexp_split_to_table", "aclexplode", "string_to_table", "generate_subscripts", "skeys", "svals") + JsonOps.srfNames

    private fun srfCall(e0: Expr.Call, scope: Scope): Bound {
        val e = SrfRewrites.rewrite(e0)
        val ctx = srfs!!
        val callsBefore = ctx.calls.size
        val args = e.args.map { bind(it, scope) }
        if (ctx.calls.size != callsBefore) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "set-returning functions in the arguments of a set-returning function are not supported yet")
        val userFns = if (e.name.name in srfNames) null else PlScopes.session.get()?.db?.functionsNamed(e.name.schema ?: "public", e.name.name)
        val call: SrfCall = if (userFns != null) {
            val (fn, bound) = UserFunctions.resolve(this, userFns, args) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name} does not exist")
            if (fn.returnKind == ReturnKind.SET_SCALAR || fn.columns.size == 1) {
                val t = if (fn.returnKind == ReturnKind.SET_SCALAR) fn.returnType!! else fn.columns[0].second
                if (t is RecordType && fn.returnKind == ReturnKind.SET_SCALAR) SrfCall(bound, t) { row, c -> c.env.callSetFunction(fn, bound.map { it.eval(row, c) }).map { it.toList() } }
                else SrfCall(bound, t) { row, c -> c.env.callSetFunction(fn, bound.map { it.eval(row, c) }).map { it[0] } }
            } else SrfCall(bound, RecordType(fn.columns)) { row, c -> c.env.callSetFunction(fn, bound.map { it.eval(row, c) }).map { it.toList() } }
        } else when (e.name.name) {
            "generate_series" -> { val (t, gen) = TableFunctions.generateSeries(this, args); SrfCall(args, t) { row, c -> gen(row, c) } }
            "jsonb_path_query", "jsonb_path_query_tz" -> {
                val arr = JsonOps.pathQueryArray(this, e.name.name, args)
                SrfCall(listOf(arr), Jsonb) { row, c -> arr.eval(row, c)?.let { v -> (JsonOps.parse(v) as com.sunbeamforce.lethe.sql.Json.Arr).elements.map { JsonbValue(Jsonb.normalize(it)) } } ?: emptyList() }
            }
            in JsonOps.srfNames -> {
                val f = JsonOps.setFunction(e.name.name)!!
                if (args.size != 1 || !(args[0].type === Jsonb || args[0].type === JsonType || args[0].type === UnknownType)) throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name}(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                val arg = if (args[0].type === UnknownType) coerce(args[0], Jsonb) else args[0]
                SrfCall(listOf(arg), JsonOps.setFunctionType(e.name.name)) { row, c -> arg.eval(row, c)?.let { f(JsonOps.parse(it)) } ?: emptyList() }
            }
            "regexp_matches", "regexp_split_to_table" -> {
                if (args.size !in 2..3 || args.any { it.type !== UnknownType && !TypeSupport.isTextLike(it.type) }) throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name}(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                val targs = args.map { coerce(it, Text) }
                val matches = e.name.name == "regexp_matches"
                SrfCall(targs, if (matches) ArrayType(Text) else Text) { row, c ->
                    val v = targs.map { it.eval(row, c) as String? }
                    if (v.any { it == null }) emptyList() else if (matches) Library.regexpMatches(v[0]!!, v[1]!!, v.getOrNull(2) ?: "") else Library.regexpSplit(v[0]!!, v[1]!!, v.getOrNull(2) ?: "")
                }
            }
            "aclexplode" -> {
                if (args.size != 1) throw PgException(SqlState.UNDEFINED_FUNCTION, "function aclexplode(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                val arg = if (args[0].type === UnknownType) coerce(args[0], ArrayType(AclItem)) else args[0]
                SrfCall(listOf(arg), RecordType(listOf("grantor" to Oid, "grantee" to Oid, "privilege_type" to Text, "is_grantable" to Bool))) { row, c -> (c.env as EngineSession).grants.explode(arg.eval(row, c) as List<*>?) }
            }
            "pg_partition_ancestors" -> {
                if (args.size != 1) throw PgException(SqlState.UNDEFINED_FUNCTION, "function pg_partition_ancestors(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                val arg = coerce(args[0], Oid)
                SrfCall(listOf(arg), Oid) { row, c -> (c.env as EngineSession).partitionAncestors(arg.eval(row, c) as Long?) }
            }
            "pg_listening_channels" -> {
                if (args.isNotEmpty()) throw PgException(SqlState.UNDEFINED_FUNCTION, "function pg_listening_channels(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                SrfCall(args, Text) { _, c -> c.env.listeningChannels() }
            }
            else -> {
                if (args.size != 1) throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name}(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                val mt = args[0].type as? MultiRangeType
                if (mt != null && e.name.name == "unnest") SrfCall(args, mt.range) { row, c -> (args[0].eval(row, c) as PgMultiRange?)?.ranges ?: emptyList<Any?>() } else {
                val at = args[0].type as? ArrayType ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${e.name.name}(${TypeSupport.display(args[0].type)}) does not exist")
                if (e.name.name == "unnest") SrfCall(args, at.element) { row, c -> (args[0].eval(row, c) as List<*>?) ?: emptyList<Any?>() }
                else SrfCall(args, RecordType(listOf("x" to at.element, "n" to Int4))) { row, c -> ((args[0].eval(row, c) as List<*>?) ?: emptyList<Any?>()).mapIndexed { i, v -> listOf(v, i + 1) } }
                }
            }
        }
        ctx.calls += call
        return BColumn(ctx.inputWidth + ctx.calls.size - 1, call.type, e.name.name)
    }

    /** A RANGE offset is read as the ordering column's own kind of number (PostgreSQL's in_range: float4 and float8 take a float8, numeric a numeric), so `'inf'` and `'NaN'` mean what they say. */
    private fun rangeOffset(x: Bound, orderType: PgType?): Bound = when {
        orderType === Float4 || orderType === Float8 -> coerce(x, Float8)
        orderType is NumericType -> coerce(x, NumericType.UNCONSTRAINED)
        else -> x
    }

    private fun windowCall(e: Expr.Call, scope: Scope): Bound {
        val w = windows ?: throw PgException("42P20", "window functions are not allowed here")
        val over = e.over!!
        val windowCallsBefore = w.calls.size
        val args = e.args.map { bind(it, scope) }
        val partition = over.partitionBy.map { bind(it, scope) }
        val order = over.orderBy.map { Triple(bind(it.expr, scope), it.descending, it.nullsFirst ?: it.descending) }
        if (w.calls.size != windowCallsBefore) throw PgException("42P20", "window function calls cannot be nested")
        val name = e.name.name
        val frame = over.frame?.let { f ->
            fun offset(b: com.sunbeamforce.lethe.sql.Expr.FrameBound) = b.offset?.let { o -> bind(o, Scope.EMPTY).let { x -> if (f.mode == com.sunbeamforce.lethe.sql.Expr.FrameMode.RANGE) rangeOffset(x, order.singleOrNull()?.first?.type) else coerce(x, Int8) } }
            WFrame(f.mode, f.start.kind, offset(f.start), f.end.kind, offset(f.end), f.exclude)
        }
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        val call = when (name) {
            "row_number", "rank", "dense_rank", "percent_rank", "cume_dist" -> { if (args.isNotEmpty()) noFn(); WindowCall(name, emptyList(), partition, order, if (name == "percent_rank" || name == "cume_dist") Float8 else Int8, null) }
            "ntile" -> { if (args.size != 1) noFn(); WindowCall(name, listOf(coerce(args[0], Int4)), partition, order, Int4, null) }
            "lag", "lead" -> {
                if (args.size !in 1..3) noFn()
                val x = defaultType(args[0])
                WindowCall(name, listOf(x) + (if (args.size > 1) listOf(coerce(args[1], Int4)) else emptyList()) + (if (args.size > 2) listOf(coerce(args[2], x.type)) else emptyList()), partition, order, x.type, null)
            }
            "first_value", "last_value" -> { if (args.size != 1) noFn(); val x = defaultType(args[0]); WindowCall(name, listOf(x), partition, order, x.type, null, frame) }
            "nth_value" -> { if (args.size != 2) noFn(); val x = defaultType(args[0]); WindowCall(name, listOf(x, coerce(args[1], Int4)), partition, order, x.type, null, frame) }
            else -> {
                if (!(Aggregates.isAggregate(name) || e.star)) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name is not a window function and is not supported with OVER")
                if (e.aggOrder.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "aggregate ORDER BY is not implemented for window functions")
                val spec = attachClauses(Aggregates.resolve(this, name, args, e.star, e.distinct), e, scope)
                WindowCall(name, spec.args, partition, order, spec.type, spec, frame)
            }
        }
        w.calls += call
        return if (grouping != null) BWindowResult(w, w.calls.size - 1, call.type) else BColumn(w.inputWidth + w.calls.size - 1, call.type, name)
    }

    private fun isTemporal(t: PgType) = TypeSupport.isTemporalPoint(t) || t === Time || t === Interval

    /** Operators with dates, times and intervals; null if neither side is temporal. */
    private fun temporalBinary(op: String, l0: Bound, r0: Bound): Bound? {
        if (!isTemporal(l0.type) && !isTemporal(r0.type)) return null
        // an untyped literal next to a temporal operand is an interval for + and - (date + '1 day'), a number otherwise
        val l = if (l0.type === UnknownType && isTemporal(r0.type)) coerce(l0, if (r0.type === Interval) Interval else Interval) else l0
        val r = if (r0.type === UnknownType && isTemporal(l.type)) coerce(r0, if (l.type === Interval || op == "*" || op == "/") (if (op == "*" || op == "/") Float8 else Interval) else Interval) else r0
        val lt = l.type; val rt = r.type
        fun call(type: PgType, f: (Array<Any?>, EvalContext) -> Any?) = fold(BCall(type, listOf(l, r), true, op, f))
        fun iv(x: Any?) = x as PgInterval
        val plus = op == "+"
        if ((op == "+" || op == "-") && rt === Time && (lt === Date || lt === Timestamp || lt === Timestamptz)) return temporalBinary(op, l, cast(r, Interval))          // a time of day acts as an interval
        if (op == "+" && lt === Time && (rt === Date || rt === Timestamp || rt === Timestamptz)) return temporalBinary(op, r, cast(l, Interval))
        if (op == "-" && TypeSupport.isTemporalPoint(lt) && TypeSupport.isTemporalPoint(rt) && lt !== rt) {          // date, timestamp and timestamptz subtract after the implicit conversion
            val target = if (lt === Timestamptz || rt === Timestamptz) Timestamptz else Timestamp
            return temporalBinary(op, coerce(l, target), coerce(r, target))
        }
        when {
            (op == "+" || op == "-") && rt === Interval && lt === Date -> return call(Timestamp) { v, _ -> PgTimestamp(DateTimeOps.addToLocal((v[0] as PgDate).days.toLong() * 86_400_000_000L, iv(v[1]), if (plus) 1 else -1)) }
            op == "+" && lt === Interval && rt === Date -> return call(Timestamp) { v, _ -> PgTimestamp(DateTimeOps.addToLocal((v[1] as PgDate).days.toLong() * 86_400_000_000L, iv(v[0]))) }
            (op == "+" || op == "-") && rt === Interval && lt === Timestamp -> return call(Timestamp) { v, _ -> PgTimestamp(DateTimeOps.addToLocal((v[0] as PgTimestamp).micros, iv(v[1]), if (plus) 1 else -1)) }
            op == "+" && lt === Interval && rt === Timestamp -> return call(Timestamp) { v, _ -> PgTimestamp(DateTimeOps.addToLocal((v[1] as PgTimestamp).micros, iv(v[0]))) }
            (op == "+" || op == "-") && rt === Interval && lt === Timestamptz -> return call(Timestamptz) { v, c -> PgTimestamp(DateTimeOps.addToInstant((v[0] as PgTimestamp).micros, iv(v[1]), c.env.session.timeZone, if (plus) 1 else -1)) }
            op == "+" && lt === Interval && rt === Timestamptz -> return call(Timestamptz) { v, c -> PgTimestamp(DateTimeOps.addToInstant((v[1] as PgTimestamp).micros, iv(v[0]), c.env.session.timeZone)) }
            (op == "+" || op == "-") && rt === Interval && lt === Time -> return call(Time) { v, _ -> val i = iv(v[1]); PgTime(Math.floorMod((v[0] as PgTime).micros + (if (plus) 1 else -1) * i.micros, 86_400_000_000L)) }
            op == "-" && lt === Time && rt === Time -> return call(Interval) { v, _ -> PgInterval(0, 0, (v[0] as PgTime).micros - (v[1] as PgTime).micros) }
            op == "-" && lt === Date && rt === Date -> return call(Int4) { v, _ -> (v[0] as PgDate).days - (v[1] as PgDate).days }
            (op == "+" || op == "-") && lt === Date && TypeSupport.isInteger(rt) -> { val i = coerce(r, Int4); return fold(BCall(Date, listOf(l, i), true, op) { v, _ -> PgDate((v[0] as PgDate).days + (if (plus) 1 else -1) * (v[1] as Int)) }) }
            op == "+" && TypeSupport.isInteger(lt) && rt === Date -> { val i = coerce(l, Int4); return fold(BCall(Date, listOf(i, r), true, op) { v, _ -> PgDate((v[1] as PgDate).days + (v[0] as Int)) }) }
            op == "-" && lt === Timestamp && rt === Timestamp -> return call(Interval) { v, _ -> DateTimeOps.difference((v[0] as PgTimestamp).micros, (v[1] as PgTimestamp).micros) }
            op == "-" && lt === Timestamptz && rt === Timestamptz -> return call(Interval) { v, _ -> DateTimeOps.difference((v[0] as PgTimestamp).micros, (v[1] as PgTimestamp).micros) }
            (op == "+" || op == "-") && lt === Interval && rt === Interval -> return call(Interval) { v, _ -> val x = iv(v[0]); val y = iv(v[1]); val s = if (plus) 1 else -1
                PgInterval(Math.addExact(x.months, s * y.months), Math.addExact(x.days, s * y.days), Math.addExact(x.micros, s * y.micros)) }
            op == "*" && lt === Interval && TypeSupport.isNumberLike(rt) -> { val f = coerce(r, Float8); return fold(BCall(Interval, listOf(l, f), true, op) { v, _ -> DateTimeOps.multiply(iv(v[0]), v[1] as Double) }) }
            op == "*" && rt === Interval && TypeSupport.isNumberLike(lt) -> { val f = coerce(l, Float8); return fold(BCall(Interval, listOf(f, r), true, op) { v, _ -> DateTimeOps.multiply(iv(v[1]), v[0] as Double) }) }
            op == "/" && lt === Interval && TypeSupport.isNumberLike(rt) -> { val f = coerce(r, Float8); return fold(BCall(Interval, listOf(l, f), true, op) { v, _ -> val d = v[1] as Double; if (d == 0.0) throw PgException.divisionByZero(); DateTimeOps.multiply(iv(v[0]), 1.0 / d) }) }
        }
        noOperator(op, lt, rt)
    }

    private fun inList(a: Bound, values: List<Bound>, negated: Boolean): Bound {
        if (Rows.isRow(a) && values.all { Rows.isRow(it) }) {
            val any = BOr(values.map { Rows.compare(this, "=", Rows.elements(a), Rows.elements(it)) })
            return if (negated) BNot(any) else any
        }
        var common = a.type
        for (v in values) common = TypeSupport.commonType(common, v.type) ?: noOperator("=", a.type, v.type)
        if (common === UnknownType) common = Text
        return BIn(coerce(a, common), values.map { coerce(it, common) }, negated)
    }

    private fun like(a: Bound, p: Bound, ci0: Boolean, negated: Boolean): Bound {
        val ci = ci0 || a.type === Citext || p.type === Citext
        if (!(TypeSupport.isTextLike(a.type) || a.type === UnknownType)) noOperator(if (ci) "~~*" else "~~", a.type, p.type)
        val l = coerce(a, Text); val r = coerce(p, Text)
        return BCall(Bool, listOf(l, r), true, "like") { v, _ -> Like.matches(v[0] as String, v[1] as String, ci) != negated }
    }

    /** Set by the engine: plans a nested SELECT whose free names may refer to [outer]. */
    internal var subqueryPlanner: ((com.sunbeamforce.lethe.sql.Statement.Select, Scope) -> Queries.QueryPlan)? = null

    private fun case(e: Expr.Case, scope: Scope): Bound {
        val conds = e.whens.map { (w, r) -> (if (e.arg != null) bind(Expr.Binary("=", e.arg!!, w), scope) else bind(w, scope)).let { boolean(it) } to bind(r, scope) }
        val results = conds.map { it.second } + listOfNotNull(e.default?.let { bind(it, scope) })
        var common: PgType = UnknownType
        for (r in results) common = (if (r.type === UnknownType) common else if (common === UnknownType) r.type else TypeSupport.commonType(common, r.type)) ?: throw PgException(SqlState.DATATYPE_MISMATCH, "CASE types ${TypeSupport.display(common)} and ${TypeSupport.display(r.type)} cannot be matched")
        if (common === UnknownType) common = Text
        return BCase(common, conds.map { (c, r) -> c to coerce(r, common) }, e.default?.let { coerce(bind(it, scope), common) })
    }

    private fun subquery(e: Expr.SubQuery, scope: Scope): Bound {
        val planner = subqueryPlanner ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "subqueries are not supported in this context")
        val plan = planner(e.query, scope)
        val rowTest = e.test?.let { it is Expr.RowCtor } == true
        if (e.kind == Expr.SubQuery.Kind.SCALAR && plan.columns.size > 1 && rowContext > 0)
            return BRowSubquery(RecordType(plan.columns.mapIndexed { i, c -> "f${i + 1}" to (if (c.type === UnknownType) Text else c.type) }), { ctx -> plan.run(ctx, ctx.env.querySnapshot()) })
        if ((e.kind == Expr.SubQuery.Kind.ANY || e.kind == Expr.SubQuery.Kind.ALL) && rowTest) {
            val test = Rows.elements(bind(e.test!!, scope))
            if (test.size != plan.columns.size) throw PgException(SqlState.SYNTAX_ERROR, "subquery has too ${if (plan.columns.size > test.size) "many" else "few"} columns")
            val commons = test.indices.map { i -> (TypeSupport.commonType(test[i].type, plan.columns[i].type) ?: noOperator(e.op ?: "=", test[i].type, plan.columns[i].type)).let { if (it === UnknownType) Text else it } }
            val converts = commons.indices.map { i -> { v: Any? -> if (v == null) null else BCast.convert(v, plan.columns[i].type, commons[i], false, session) } }
            return BRowSubqueryAnyAll(test.indices.map { coerce(test[it], commons[it]) }, e.op ?: "=", e.kind == Expr.SubQuery.Kind.ALL, converts) { ctx -> plan.run(ctx, ctx.env.querySnapshot()) }
        }
        if (e.kind != Expr.SubQuery.Kind.EXISTS && plan.columns.size != 1) throw PgException(SqlState.SYNTAX_ERROR, "subquery must return only one column")
        val run: (EvalContext) -> List<Array<Any?>> = { ctx -> plan.run(ctx, ctx.env.querySnapshot()) }
        return when (e.kind) {
            Expr.SubQuery.Kind.EXISTS -> BSubquery(Bool, e.kind, null, null, null, null, run)
            Expr.SubQuery.Kind.SCALAR -> BSubquery(plan.columns[0].type.let { if (it === UnknownType) Text else it }, e.kind, null, null, null, null, run)
            Expr.SubQuery.Kind.ARRAY -> plan.columns[0].type.let { ct ->
                val sq = BSubquery(ArrayType(if (ct === UnknownType) Text else ct), e.kind, null, null, null, null, run)
                if (ct !is ArrayType) sq else BCall(ct, listOf(sq), true, "array") { v, _ -> @Suppress("UNCHECKED_CAST") ArrayFunctions.stack((v[0] as List<List<Any?>?>), "null array element is not allowed in a multidimensional array", "multidimensional arrays must have array expressions with matching dimensions") }
            }
            else -> {
                val test = bind(e.test!!, scope)
                val inner = plan.columns[0].type
                val common = TypeSupport.commonType(test.type, inner) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(test.type)} ${e.op} ${TypeSupport.display(inner)}")
                val c = if (common === UnknownType) Text else common
                BSubquery(Bool, e.kind, coerce(test, c), e.op, c, inner, run)
            }
        }
    }

    private fun coalesce(args: List<Bound>): Bound {
        var common: PgType = UnknownType
        for (a in args) common = (if (a.type === UnknownType) common else if (common === UnknownType) a.type else TypeSupport.commonType(common, a.type)) ?: throw PgException(SqlState.DATATYPE_MISMATCH, "COALESCE types ${TypeSupport.display(common)} and ${TypeSupport.display(a.type)} cannot be matched")
        if (common === UnknownType) common = Text
        return BCoalesce(common, args.map { coerce(it, common) })
    }

    /** Constant-folds a call whose arguments are all constants, so literals like `1 + 2` cost nothing at run time. */
    /** Conversions that depend on the session time zone must run per statement, never at bind time. */
    private fun sessionDependent(from: PgType, to: PgType) = from === Timestamptz || to === Timestamptz || from === TimeTz || to === TimeTz || (from is RangeType && from.subtype === Timestamptz) || (to is RangeType && to.subtype === Timestamptz)

    private fun fold(c: BCall): Bound = if (c.args.all { it is BConst } && c.type !== Timestamptz && c.args.none { it.type === Timestamptz }) BConst(c.eval(emptyArray(), EvalContext(emptyArray(), NoEnv)), c.type) else c
}

/** Environment for folding at bind time; only pure expressions are folded, so no session service is ever reached. */
internal object NoEnv : EvalEnv {
    override val session = Session.DEFAULT
    override val userName = ""; override val databaseName = ""
    override fun querySnapshot() = error("not constant")
    override fun serialSequence(table: String, column: String) = error("not constant")
    override fun advisoryLock(key: AdvisoryKey, shared: Boolean, xact: Boolean, wait: Boolean) = error("not constant")
    override fun advisoryUnlock(key: AdvisoryKey, shared: Boolean) = error("not constant")
    override fun advisoryUnlockAll() = error("not constant")
    override fun notify(channel: String, payload: String) = error("not constant")
    override fun sleep(seconds: Double) = error("not constant")
    override fun tick() {}
    override fun plFrame(): PlFrame = error("not constant")
    override fun callFunction(fn: UserFunction, args: List<Any?>): Any? = error("not constant")
    override fun callSetFunction(fn: UserFunction, args: List<Any?>): List<Array<Any?>> = error("not constant")
    override fun relationName(oid: Long): String = error("not constant")
    override fun relationDisplay(oid: Long): String = error("not constant")
    override fun injectFault(sqlState: String, pattern: String?, times: Int) = error("not constant")
    override fun clearFaults() = error("not constant")
    override fun cancelBackend(target: Int, terminate: Boolean) = error("not constant")
    override fun listeningChannels(): List<String> = error("not constant")
    override val pid = 0
    override fun setConfig(name: String, value: String, local: Boolean) = error("not constant")
    override fun statementTime(): PgTimestamp = error("not constant")
    override fun clockTime(): PgTimestamp = error("not constant")
    override fun now() = error("not constant"); override fun nextval(sequence: String) = error("not constant")
    override fun currval(sequence: String) = error("not constant"); override fun setval(sequence: String, value: Long) = error("not constant"); override fun setval(sequence: String, value: Long, isCalled: Boolean) = error("not constant")
}

/** POSIX regular-expression operators, translated to java.util.regex (the common subset is identical); patterns are cached. */
internal object Regex {
    private val cache = object : LinkedHashMap<String, java.util.regex.Pattern>(64, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, java.util.regex.Pattern>) = size > 256 }

    @Synchronized fun pattern(p: String, ci: Boolean): java.util.regex.Pattern = cache.getOrPut((if (ci) "i:" else "c:") + p) {
        try { java.util.regex.Pattern.compile(p, if (ci) java.util.regex.Pattern.CASE_INSENSITIVE else 0) }
        catch (e: java.util.regex.PatternSyntaxException) { throw PgException("2201B", "invalid regular expression: ${e.description}") }
    }

    fun matches(text: String, pattern: String, ci: Boolean) = pattern(pattern, ci).matcher(text).find()
}

/** SQL LIKE matching with the default `\` escape; `_` is any one character and `%` any run. ILIKE folds ASCII case only, as the C locale does. */
internal object Like {
    fun matches(text: String, pattern: String, ci: Boolean): Boolean {
        val t = if (ci) Functions.asciiLower(text) else text; val p = if (ci) Functions.asciiLower(pattern) else pattern
        return match(t, 0, p, 0)
    }

    private fun match(t: String, ti0: Int, p: String, pi0: Int): Boolean {
        var ti = ti0; var pi = pi0
        while (pi < p.length) {
            val c = p[pi]
            when {
                c == '%' -> {
                    while (pi < p.length && p[pi] == '%') pi++
                    if (pi == p.length) return true
                    var k = ti
                    while (k <= t.length) { if (match(t, k, p, pi)) return true; if (k < t.length) k += Character.charCount(t.codePointAt(k)) else break }
                    return false
                }
                c == '_' -> { if (ti >= t.length) return false; ti += Character.charCount(t.codePointAt(ti)); pi++ }
                else -> {
                    var lit = c
                    if (c == '\\') { pi++; if (pi >= p.length) throw PgException(SqlState.INVALID_ESCAPE_SEQUENCE, "LIKE pattern must not end with escape character"); lit = p[pi] }
                    if (ti >= t.length || t[ti] != lit) return false
                    ti++; pi++
                }
            }
        }
        return ti == t.length
    }
}

/** The collations Lethe accepts by name; text is always ordered bytewise (C), so the name only has to exist. */
internal val KNOWN_COLLATIONS = setOf("c", "posix", "default", "ucs_basic", "en_us", "en_us.utf8", "und-x-icu")
