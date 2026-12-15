// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.FunctionRef

/** The `tablefunc` extension: `crosstab` (and `crosstab2` to `crosstab4`), `normal_rand` and `connectby`, as table functions. */
internal object Tablefunc {
    private val names = setOf("crosstab", "crosstab2", "crosstab3", "crosstab4", "normal_rand", "connectby")

    private fun invalidReturn(): Nothing = throw PgException("42804", "invalid return type")
    // 17 reworked the checks of crosstab: the same mistakes get the codes of a type error and of an invalid argument
    private fun countMismatch(): Nothing = throw if (PostgresVersion.default.major >= 17) PgException("42804", "invalid crosstab return type") else PgException(SqlState.SYNTAX_ERROR, "invalid return type")
    private fun incompatible(): Nothing = throw if (PostgresVersion.default.major >= 17) PgException("42804", "invalid crosstab return type") else PgException(SqlState.SYNTAX_ERROR, "return and sql tuple descriptions are incompatible")
    private fun badCategories(): Nothing = throw if (PostgresVersion.default.major >= 17) PgException("22023", "invalid crosstab categories query") else PgException(SqlState.SYNTAX_ERROR, "provided \"categories\" SQL must return 1 column of at least one row")
    private fun invalidSource(detail: String): Nothing = throw PgException("22023", "invalid source data SQL statement").withDetail(detail)

    /** Runs [sql] as a read-only query of the calling session: its columns and rows. */
    private fun query(ctx: EvalContext, sql: String): Result.Rows {
        val s = ctx.env as EngineSession
        val first = sql.trimStart().takeWhile { !it.isWhitespace() && it != '(' }.uppercase()
        if (first !in setOf("SELECT", "WITH", "VALUES", "TABLE", "(")) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$first is not allowed in a non-volatile function")
        return s.plRun(s.prepare(sql, emptyList()), emptyList()) as? Result.Rows ?: throw PgException("22023", "invalid source data SQL statement")
    }

    fun plan(s: EngineSession, f: FunctionRef, a: Analyzer, argScope: Scope): Queries.FromPlan? {
        val name = f.call.name.name
        if (name !in names || !s.db.extensions.containsKey("tablefunc")) return null
        val args = f.call.args.map { a.bind(it, argScope) }
        val q = f.alias ?: name
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        fun text(i: Int) = a.coerce(args[i], Text)
        fun int(i: Int) = a.coerce(args[i], Int4)
        fun columns(types: List<PgType>, defaultNames: List<String>) = types.mapIndexed { i, t -> ScopeColumn(q, f.columnAliases.getOrNull(i) ?: defaultNames[i], t, i) }
        fun defTypes(): List<PgType> {
            if (f.columnDefs.isEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "a column definition list is required for functions returning \"record\"")
            return f.columnDefs.map { TypeSupport.unwrap(TypeSupport.resolve(it.second)) }
        }
        when (name) {
            "normal_rand" -> {
                if (args.size != 3) noFn()
                val n = int(0); val mean = a.coerce(args[1], Float8); val sd = a.coerce(args[2], Float8)
                return Queries.FromPlan(Scope(listOf(ScopeColumn(q, f.columnAliases.firstOrNull() ?: f.alias ?: name, Float8, 0)))) { ctx, _ ->
                    val count = n.eval(emptyArray(), ctx) as Int?; val m = mean.eval(emptyArray(), ctx) as Double?; val d = sd.eval(emptyArray(), ctx) as Double?
                    if (count == null || m == null || d == null) return@FromPlan emptyList<Array<Any?>>()
                    if (count < 0) throw PgException("22023", "number of rows cannot be negative")
                    val rnd = java.util.concurrent.ThreadLocalRandom.current()
                    List(count) { arrayOf<Any?>(m + d * rnd.nextGaussian()) }
                }
            }
            "crosstab2", "crosstab3", "crosstab4" -> {
                if (args.size != 1) noFn()
                val n = name.last().digitToInt(); val sql = text(0)
                val cols = (0..n).map { i -> ScopeColumn(q, f.columnAliases.getOrNull(i) ?: (if (i == 0) "row_name" else "category_$i"), Text, i) }
                return Queries.FromPlan(Scope(cols)) { ctx, _ ->
                    val src = sql.eval(emptyArray(), ctx) as String? ?: return@FromPlan emptyList<Array<Any?>>()
                    pivotPositional(ctx, src, n)
                }
            }
            "crosstab" -> {
                if (args.isEmpty() || args.size > 3) noFn()
                val types = defTypes()
                val sql = text(0)
                val categories: Bound? = if (args.size >= 2 && args[1].type !== Int4) a.coerce(args[1], Text) else null
                if (args.size == 3 && args[2].type !== Bool && args[2].type !== UnknownType) noFn()
                val nCols = if (args.size == 2 && categories == null) int(1) else null
                if (types.size < 2) invalidReturn()
                return Queries.FromPlan(Scope(columns(types, f.columnDefs.map { it.first }))) { ctx, _ ->
                    val src = sql.eval(emptyArray(), ctx) as String? ?: return@FromPlan emptyList<Array<Any?>>()
                    if (src.isBlank()) return@FromPlan emptyList<Array<Any?>>()
                    val cats: List<String?>? = categories?.let { c ->
                        val csql = c.eval(emptyArray(), ctx) as String? ?: return@FromPlan emptyList<Array<Any?>>()
                        val r = query(ctx, csql)
                        if (r.columns.size != 1 || r.rows.isEmpty()) badCategories()
                        r.rows.map { row -> row[0]?.let { r.columns[0].type.format(it, ctx.env.session) } }
                    }
                    val rs = query(ctx, src)
                    val needed = if (cats == null) 3 else 3
                    if (cats == null && rs.columns.size != 3) invalidSource("The provided SQL must return 3 columns: rowid, category, and values.")
                    if (cats != null && rs.columns.size < 3) invalidSource("The provided SQL must return 3 columns: rowid, category, and values.")
                    val extra = if (cats != null) rs.columns.size - 3 else 0
                    if (types.size != 1 + extra + (cats?.size ?: (types.size - 1 - extra))) countMismatch()
                    if (types[0].oid != rs.columns[0].type.oid) invalidReturn()
                    for (i in 0 until extra) if (types[1 + i].oid != rs.columns[1 + i].type.oid) invalidReturn()
                    val valueType = rs.columns.last().type
                    for (i in 1 + extra until types.size) if (types[i].oid != valueType.oid) incompatible()
                    val width = types.size - 1 - extra
                    val out = ArrayList<Array<Any?>>()
                    var current: Array<Any?>? = null; var currentKey: String? = null; var started = false; var pos = 0
                    for (row in rs.rows) {
                        val key = row[0]?.let { rs.columns[0].type.format(it, ctx.env.session) }
                        if (!started || key != currentKey) {
                            current = arrayOfNulls(types.size); current[0] = row[0]
                            for (i in 0 until extra) current[1 + i] = row[1 + i]
                            out += current; currentKey = key; started = true; pos = 0
                        }
                        val value = row[row.size - 1]
                        if (cats == null) { if (pos < width) current!![1 + extra + pos] = value; pos++ }
                        else { val c = row[row.size - 2]?.let { rs.columns[row.size - 2].type.format(it, ctx.env.session) }; val at = cats.indexOf(c); if (c != null && at >= 0) current!![1 + extra + at] = value }
                    }
                    out
                }
            }
            else -> {                      // connectby
                if (args.size !in 5..7) noFn()
                val rel = text(0); val keyFld = text(1); val parentFld = text(2)
                // (rel, key, parent, start, depth[, delim]) or (rel, key, parent, orderby, start, depth[, delim]); six arguments are the first form with a delimiter when the fifth is the depth
                val hasOrder = args.size == 7 || (args.size == 6 && args[4].type !== Int4)
                val orderFld = if (hasOrder) text(3) else null
                val startIdx = if (hasOrder) 4 else 3
                val start = text(startIdx); val depth = int(startIdx + 1)
                val delim = if (args.size == startIdx + 3) text(startIdx + 2) else null
                val types = defTypes()
                val expected = 3 + (if (delim != null) 1 else 0) + (if (hasOrder) 1 else 0)
                if (types.size != expected) invalidReturn()
                return Queries.FromPlan(Scope(columns(types, f.columnDefs.map { it.first }))) { ctx, _ ->
                    val r = rel.eval(emptyArray(), ctx) as String?; val kf = keyFld.eval(emptyArray(), ctx) as String?; val pf = parentFld.eval(emptyArray(), ctx) as String?
                    val sv = start.eval(emptyArray(), ctx) as String?; val dp = depth.eval(emptyArray(), ctx) as Int?
                    val of = orderFld?.eval(emptyArray(), ctx) as String?; val dl = delim?.eval(emptyArray(), ctx) as String?
                    if (r == null || kf == null || pf == null || sv == null || dp == null || (hasOrder && of == null) || (delim != null && dl == null)) return@FromPlan emptyList<Array<Any?>>()
                    val probe = query(ctx, "select $kf, $pf${if (of != null) ", $of" else ""} from $r limit 0")
                    if (types[0].oid != probe.columns[0].type.oid || types[1].oid != probe.columns[1].type.oid) invalidReturn()
                    if (of != null && types.last().oid != probe.columns[2].type.oid) invalidReturn()
                    val all = query(ctx, "select $kf, $pf${if (of != null) ", $of" else ""} from $r").rows
                    val keyType = probe.columns[0].type
                    fun text0(v: Any?) = v?.let { keyType.format(it, ctx.env.session) }
                    val out = ArrayList<Array<Any?>>()
                    fun emit(key: Any?, parent: Any?, level: Int, branch: String?, order: Any?) {
                        val row = arrayOfNulls<Any?>(types.size); row[0] = key; row[1] = parent; row[2] = level
                        var at = 3; if (dl != null) row[at++] = branch; if (of != null) row[at] = out.size + 1          // the extra column counts the rows in the order they come
                        out += row
                    }
                    fun walk(keyText: String, level: Int, branch: String, path: List<String>) {
                        var kids = all.filter { it[1]?.let { p -> probe.columns[1].type.format(p, ctx.env.session) } == keyText }
                        if (of != null) kids = kids.sortedWith { x, y -> if (x[2] == null && y[2] == null) 0 else if (x[2] == null) 1 else if (y[2] == null) -1 else TypeSupport.compare(x[2]!!, y[2]!!) }
                        for (k in kids) {
                            val kt = text0(k[0]) ?: continue
                            val nb = if (dl != null) branch + dl + kt else branch
                            if (kt in path) throw PgException("42P19", "infinite recursion detected")
                            emit(k[0], k[1], level, nb, k.getOrNull(2))
                            if (dp <= 0 || level < dp) walk(kt, level + 1, nb, path + kt)
                        }
                    }
                    val startRow = all.firstOrNull { text0(it[0]) == sv }
                    val branch0 = sv
                    emit(startRow?.get(0) ?: types[0].parse(sv, ctx.env.session), null, 0, branch0, null)
                    walk(sv, 1, branch0, listOf(sv))
                    out
                }
            }
        }
    }

    private fun pivotPositional(ctx: EvalContext, sql: String, n: Int): List<Array<Any?>> {
        val rs = query(ctx, sql)
        if (rs.columns.size != 3) invalidSource("The provided SQL must return 3 columns: rowid, category, and values.")
        val out = ArrayList<Array<Any?>>()
        var current: Array<Any?>? = null; var key: String? = null; var started = false; var pos = 0
        for (row in rs.rows) {
            val k = row[0]?.let { rs.columns[0].type.format(it, ctx.env.session) }
            if (!started || k != key) { current = arrayOfNulls(n + 1); current[0] = k; out += current; key = k; started = true; pos = 0 }
            if (pos < n) current!![1 + pos] = row[2]?.let { rs.columns[2].type.format(it, ctx.env.session) }
            pos++
        }
        return out
    }
}
