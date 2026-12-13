// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** `ROW(a, b) = ROW(c, d)` and the other row-wise operations: the fields are compared pair by pair with SQL's NULL rules. */
internal class BRowCmp(val op: String, val lefts: List<Bound>, val rights: List<Bound>) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = Rows.cmp(op, lefts.map { it.eval(row, ctx) }, rights.map { it.eval(row, ctx) })
}

/** A subquery that returns one row of several columns, as the other side of a row comparison: the value is that row, or NULL when there is none. */
internal class BRowSubquery(type: RecordType, private val run: (EvalContext) -> List<Array<Any?>>) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val rows = run(ctx)
        if (rows.size > 1) throw PgException("21000", "more than one row returned by a subquery used as an expression")
        return rows.firstOrNull()?.toList()
    }
}

/** `(a, b) IN (SELECT x, y ...)` and `= ANY` / `<> ALL` with row operands. */
internal class BRowSubqueryAnyAll(private val test: List<Bound>, private val op: String, private val all: Boolean, private val converts: List<(Any?) -> Any?>, private val run: (EvalContext) -> List<Array<Any?>>) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val left = test.map { it.eval(row, ctx) }
        var sawNull = false
        for (r in run(ctx)) {
            val right = r.mapIndexed { i, v -> converts[i](v) }
            val res = Rows.cmp(op, left, right)
            if (res == null) sawNull = true
            else if (!all && res) return true
            else if (all && !res) return false
        }
        return if (sawNull) null else all
    }
}

/** `record IS [NOT] NULL`: true when the value or every field is NULL (IS NOT NULL: when no field is). */
internal class BRecordNull(val arg: Bound, val negated: Boolean) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val v = arg.eval(row, ctx) as List<*>? 
        return if (negated) v != null && v.none { it == null } else v == null || v.all { it == null }
    }
}

internal object Rows {
    /** The value of a row-wise operation on already evaluated fields; null is SQL unknown. */
    fun cmp(op: String, l: List<Any?>, r: List<Any?>): Boolean? {
        when (op) {
            "=", "<>", "!=" -> {
                var sawNull = false
                for (i in l.indices) {
                    if (l[i] == null || r[i] == null) { sawNull = true; continue }
                    val same = TypeSupport.compare(l[i]!!, r[i]!!) == 0
                    if (op == "=" && !same) return false
                    if (op != "=" && !same) return true
                }
                return if (sawNull) null else op == "="
            }
            "is distinct", "is not distinct" -> {
                var distinct = false
                for (i in l.indices) {
                    val same = if (l[i] == null || r[i] == null) l[i] == null && r[i] == null else TypeSupport.compare(l[i]!!, r[i]!!) == 0
                    if (!same) { distinct = true; break }
                }
                return distinct == (op == "is distinct")
            }
            else -> {
                // ordering: the first pair that differs decides; a NULL before that makes the result unknown
                for (i in l.indices) {
                    if (l[i] == null || r[i] == null) return null
                    val c = TypeSupport.compare(l[i]!!, r[i]!!)
                    if (c != 0) return when (op) { "<", "<=" -> c < 0; else -> c > 0 }
                }
                return op == "<=" || op == ">="
            }
        }
    }

    /** The fields of a record-valued operand as separate expressions. */
    fun fields(b: Bound): List<Bound> = if (isRow(b)) elements(b) else (b.type as RecordType).fields.mapIndexed { i, f -> BFieldSelect(b, i, f.second) }

    fun isRow(b: Bound) = b is BCall && b.name == "row"

    fun elements(b: Bound): List<Bound> = (b as BCall).args

    /** `ROW(...)`: a record with fields f1, f2, ...; an untyped literal becomes text. Not folded, so the comparison rules can still see it is a row constructor. */
    fun construct(a: Analyzer, args: List<Bound>): Bound {
        return BCall(RecordType(args.mapIndexed { i, e -> "f${i + 1}" to (if (e.type === UnknownType) Text else e.type) }), args, false, "row") { v, _ -> v.toList() }
    }

    /** Both sides are row constructors (or one is and the other a multi-column subquery): the pairs get a common type each. */
    fun compare(a: Analyzer, op: String, l: List<Bound>, r: List<Bound>): Bound {
        if (l.size != r.size) throw PgException(SqlState.SYNTAX_ERROR, "unequal number of entries in row expressions")
        val ls = ArrayList<Bound>(); val rs = ArrayList<Bound>()
        for (i in l.indices) {
            val t = TypeSupport.commonType(l[i].type, r[i].type) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l[i].type)} $op ${TypeSupport.display(r[i].type)}")
            val c = if (t === UnknownType) Text else t
            ls += a.coerce(l[i], c); rs += a.coerce(r[i], c)
        }
        return BRowCmp(op, ls, rs)
    }

    /** The new value of a column for `SET col.field[i] = value`: the current value with that part replaced; NULL parts are created on the way. */
    fun assignInto(a: Analyzer, scope: Scope, current: Bound, path: List<com.sunbeamforce.lethe.sql.Statement.PathStep>, value: com.sunbeamforce.lethe.sql.Expr, what: String): Bound {
        // walk the types to find the type of the part being set
        var type: PgType = current.type
        val steps = ArrayList<Any>()          // Int field index, or a Bound subscript
        for (p in path) when (p) {
            is com.sunbeamforce.lethe.sql.Statement.PathStep.Field -> {
                val rt = type as? RecordType ?: throw PgException("42804", "cannot assign to field \"${p.name}\" of column \"$what\" because its type ${TypeSupport.display(type)} is not a composite type")
                val i = rt.fields.indexOfFirst { it.first == p.name }
                if (i < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "cannot assign to field \"${p.name}\" of column \"$what\" because there is no such column in data type ${TypeSupport.display(type)}")
                steps += i; type = rt.fields[i].second
            }
            is com.sunbeamforce.lethe.sql.Statement.PathStep.Index -> {
                if (path.size == 1 && GeometryFunctions.isSubscriptable(type)) return GeometryFunctions.assignElement(a, scope, current, p.index, value, what)
                val at = type as? ArrayType ?: throw PgException("42804", "cannot subscript type ${TypeSupport.display(type)} because it does not support subscripting")
                steps += a.coerce(a.bind(p.index, scope), Int4); type = at.element
            }
        }
        val newValue = a.coerce(a.bind(value, scope), type, assignment = true, what = "column \"$what\"")
        val subs = steps.filterIsInstance<Bound>()
        return BCall(current.type, listOf(current, newValue) + subs, false, "assign") { v, _ ->
            var next = 2
            val plan = steps.map { s -> if (s is Int) s else v[next++] as Int? }
            set(v[0], current.type, plan, 0, v[1])
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun set(cur: Any?, type: PgType, plan: List<Any?>, at: Int, value: Any?): Any? {
        if (at == plan.size) return value
        val step = plan[at]
        if (type is RecordType) {
            val idx = step as Int
            val list = ((cur as List<Any?>?) ?: List(type.fields.size) { null }).toMutableList()
            list[idx] = set(list[idx], type.fields[idx].second, plan, at + 1, value)
            return list
        }
        type as ArrayType
        val index = step as Int? ?: throw PgException("2202E", "array subscript in assignment must not be null")
        val arr = cur as List<Any?>?
        val dims = if (arr == null) IntArray(0) else ArrayValues.dims(arr)
        if (dims.size > 1) throw PgException("0A000", "assignment to elements of multidimensional arrays is not supported")
        val lo = if (arr == null || arr.isEmpty()) index else ArrayValues.lowers(arr)[0]
        val old = arr ?: emptyList()
        val hi = if (old.isEmpty()) index else lo + old.size - 1
        val newLo = minOf(lo, index); val newHi = maxOf(hi, index)
        if (newHi.toLong() - newLo.toLong() + 1 > 134_217_727L) throw PgException("54000", "array size exceeds the maximum allowed (134217727)")
        val out = ArrayList<Any?>(newHi - newLo + 1)
        for (k in newLo..newHi) out += if (old.isNotEmpty() && k in lo..hi) old[k - lo] else null
        out[index - newLo] = set(out[index - newLo], type.element, plan, at + 1, value)
        return ArrayValues.make(intArrayOf(out.size), intArrayOf(newLo), out)
    }
}
