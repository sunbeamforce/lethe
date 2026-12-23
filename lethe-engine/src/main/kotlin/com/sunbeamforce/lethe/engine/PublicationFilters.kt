// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.registry.Registry
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.engine.types.TypeSupport
import com.sunbeamforce.lethe.engine.types.UnknownType
import com.sunbeamforce.lethe.sql.Expr

/** What the server's own `pg_proc`, `pg_operator` and `pg_cast` say about the built-in functions, operators and casts. */
internal object BuiltinCatalog {
    class Proc(val oid: Long, val name: String, val arguments: List<Long>, val volatility: Char, val aggregate: Boolean)

    private class Tables(
        val byName: Map<String, List<Proc>>,
        val byOid: Map<Long, Proc>,
        val operators: Map<Triple<String, Long, Long>, String>,
        val casts: Map<Pair<Long, Long>, Pair<Long, Char>>,
    )

    private val tables: Tables by lazy {
        val major = PostgresVersion.default.major
        val procRows = Registry.rows("pg_proc", major)
        val oid = procRows.column("oid")
        val name = procRows.column("proname")
        val arguments = procRows.column("proargtypes")
        val volatility = procRows.column("provolatile")
        val kind = procRows.column("prokind")
        val procs = procRows.rows.map { row ->
            Proc(
                row[oid].orEmpty().toLong(), row[name].orEmpty(),
                row[arguments].orEmpty().split(' ').filter { it.isNotEmpty() }.map { it.toLong() },
                row[volatility].orEmpty().single(), row[kind] == "a" || row[kind] == "w",
            )
        }
        val operatorRows = Registry.rows("pg_operator", major)
        val operators = HashMap<Triple<String, Long, Long>, String>()
        for (row in operatorRows.rows) {
            val code = row[operatorRows.column("oprcode")].orEmpty()
            operators[Triple(row[operatorRows.column("oprname")].orEmpty(), row[operatorRows.column("oprleft")].orEmpty().toLong(),
                row[operatorRows.column("oprright")].orEmpty().toLong())] = code
        }
        val castRows = Registry.rows("pg_cast", major)
        val casts = HashMap<Pair<Long, Long>, Pair<Long, Char>>()
        for (row in castRows.rows) {
            casts[row[castRows.column("castsource")].orEmpty().toLong() to row[castRows.column("casttarget")].orEmpty().toLong()] =
                row[castRows.column("castfunc")].orEmpty().toLong() to row[castRows.column("castmethod")].orEmpty().single()
        }
        Tables(procs.groupBy { it.name }, procs.associateBy { it.oid }, operators, casts)
    }

    fun procs(name: String): List<Proc> = tables.byName[name].orEmpty()
    fun proc(oid: Long): Proc? = tables.byOid[oid]
    fun operatorFunction(name: String, left: Long, right: Long): String? = tables.operators[Triple(name, left, right)]

    /** The functions of the operators called [name] whose known side is [left] or [right] (the other side is not known). */
    fun operatorFunctions(name: String, left: Long?, right: Long?): List<String> =
        tables.operators
            .filter { (key, _) -> key.first == name && (left == null || key.second == left) && (right == null || key.third == right) }
            .values.toList()
    fun cast(source: Long, target: Long): Pair<Long, Char>? = tables.casts[source to target]
}

/** The least stable volatility among [procs]: i, then s, then v. */
private fun worst(procs: List<BuiltinCatalog.Proc>): Char =
    if (procs.any { it.volatility == 'v' }) 'v' else if (procs.any { it.volatility == 's' }) 's' else 'i'

/**
 * Decides whether a row filter uses only what the server allows: columns, constants, immutable built-in functions,
 * operators and casts. A function, operator or cast is looked up by the types of its arguments; when the types cannot be
 * told, the least stable function of that name counts.
 */
internal class FilterChecker(private val s: EngineSession, private val table: Table) {
    /** The verdict for one expression: valid, mutable (stable or volatile) or not allowed at all. */
    enum class Verdict { VALID, MUTABLE, INVALID }

    private val analyzer = Analyzer(s.session)
    private val scope = Queries.scopeOf(table, null)

    fun verdict(filter: Expr): Verdict {
        var result = Verdict.VALID
        fun note(v: Verdict) {
            if (v == Verdict.INVALID || (v == Verdict.MUTABLE && result == Verdict.VALID)) result = v
        }
        AstWalk.visit(filter) { node, inSub ->
            if (inSub) {
                note(Verdict.INVALID)
                return@visit
            }
            when (node) {
                is Expr.SubQuery, is Expr.Param, is Expr.WholeRow, is Expr.FieldStar -> note(Verdict.INVALID)
                is Expr.Call -> note(call(node))
                is Expr.Binary -> note(binary(node))
                is Expr.Cast -> note(cast(node))
                else -> {}
            }
        }
        return result
    }

    private fun typeOf(e: Expr): PgType? = try {
        analyzer.bind(e, scope).type.takeIf { it !== UnknownType }
    } catch (e: RuntimeException) {
        null
    }

    private fun oid(type: PgType): Long = Catalogs.typeOidOf(type)

    private fun volatility(v: Char) = when (v) {
        'i' -> Verdict.VALID
        else -> Verdict.MUTABLE
    }

    private fun call(call: Expr.Call): Verdict {
        if (call.over != null || call.star || call.distinct) return Verdict.INVALID
        if (s.db.functionsNamed(call.name.schema ?: "public", call.name.name).isNotEmpty()) return Verdict.INVALID
        val named = BuiltinCatalog.procs(call.name.name).filter { it.arguments.size == call.args.size }
        if (named.isEmpty()) return Verdict.INVALID
        if (named.any { it.aggregate }) return Verdict.INVALID
        val types = call.args.map { typeOf(it)?.let(::oid) ?: TEXT }
        val exact = named.filter { it.arguments == types }
        return volatility(worst(exact.ifEmpty { named }))
    }

    private fun binary(binary: Expr.Binary): Verdict {
        val left = typeOf(binary.left)?.let(::oid)
        val right = typeOf(binary.right)?.let(::oid)
        if (left == null && right == null) return Verdict.VALID
        // a bare literal takes the type of the other side
        val same = BuiltinCatalog.operatorFunction(binary.op, left ?: right ?: 0L, right ?: left ?: 0L)
        val codes = if (left != null && right != null || same != null) listOfNotNull(
            if (left != null && right != null) BuiltinCatalog.operatorFunction(binary.op, left, right) else same,
        ) else BuiltinCatalog.operatorFunctions(binary.op, left, right)
        val procs = codes.flatMap { code -> code.toLongOrNull()?.let { listOfNotNull(BuiltinCatalog.proc(it)) } ?: BuiltinCatalog.procs(code) }
        return if (procs.isEmpty()) Verdict.VALID else volatility(worst(procs))
    }

    private fun cast(cast: Expr.Cast): Verdict {
        if (cast.arg is Expr.Const) return Verdict.VALID
        val source = typeOf(cast.arg) ?: return Verdict.VALID
        val target = TypeSupport.resolve(cast.type)
        if (oid(source) == oid(target)) return Verdict.VALID
        val known = BuiltinCatalog.cast(oid(source), oid(target))
        if (known == null) {
            // no cast row: text to anything and anything to text go through the type's input and output functions
            val textual = TypeSupport.isTextLike(source) != TypeSupport.isTextLike(target)
            return if (textual) Verdict.INVALID else Verdict.VALID
        }
        return when (known.second) {
            'f' -> BuiltinCatalog.proc(known.first)?.let { volatility(it.volatility) } ?: Verdict.VALID
            'i' -> Verdict.INVALID
            else -> Verdict.VALID
        }
    }

    private companion object {
        const val TEXT = 25L
    }
}
