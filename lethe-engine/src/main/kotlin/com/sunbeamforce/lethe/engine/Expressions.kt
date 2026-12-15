// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** What expressions may ask of the running session. */
internal interface EvalEnv {
    /** The snapshot the running statement reads with (subqueries use it). */
    fun querySnapshot(): com.sunbeamforce.lethe.engine.storage.Snapshot
    val session: Session
    val userName: String
    val databaseName: String
    /** `current_user`: the role set by SET ROLE, or the session user. */
    fun currentUserName(): String = userName
    /** `session_user`: the user the connection was made as, or the one SET SESSION AUTHORIZATION chose. */
    fun sessionUserName(): String = userName
    /** `current_schemas(include_implicit)`: the schemas search_path names that exist, with this session's temporary schema and pg_catalog in front when [implicit]. */
    fun currentSchemas(implicit: Boolean): List<String> = if (implicit) listOf("pg_catalog", "public") else listOf("public")
    /** `current_schema()`: the first existing schema of search_path, or null. */
    fun currentSchema(): String? = "public"
    /** `pg_my_temp_schema()`: the oid of this session's temporary schema, 0 before it has one. */
    fun tempSchemaOid(): Long = 0L
    fun isOtherTempSchemaOid(oid: Long): Boolean = false
    /** `pg_table_is_visible(oid)`: is the relation found by its bare name, that is, on the search path and not hidden by an earlier schema's relation of the same name. */
    fun relationVisible(oid: Long): Boolean = true
    fun now(): PgTimestamp
    /** `statement_timestamp()`: when the current statement started. */
    fun statementTime(): PgTimestamp
    /** `clock_timestamp()`: the wall clock right now. */
    fun clockTime(): PgTimestamp
    fun nextval(sequence: String): Long
    fun currval(sequence: String): Long
    /** `lastval()`: the value `nextval` last returned in this session. */
    fun lastval(): Long = error("not constant")
    fun setval(sequence: String, value: Long): Long
    /** `setval(seq, value, is_called)`: with [isCalled] false the next `nextval` returns [value] itself. */
    fun setval(sequence: String, value: Long, isCalled: Boolean): Long
    /** `pg_get_serial_sequence`: the qualified name of the sequence behind a serial/identity column, or null. */
    fun serialSequence(table: String, column: String): String?
    /** Advisory lock on [key] at session or transaction level; with [wait] it blocks until free, otherwise answers whether it was taken. */
    fun advisoryLock(key: AdvisoryKey, shared: Boolean, xact: Boolean, wait: Boolean): Boolean
    fun advisoryUnlock(key: AdvisoryKey, shared: Boolean): Boolean
    fun advisoryUnlockAll()
    /** `NOTIFY` / `pg_notify`: queued until the transaction commits. */
    fun notify(channel: String, payload: String)
    /** `pg_sleep`: waits for [seconds] (and later honours cancellation and `statement_timeout`). */
    fun sleep(seconds: Double)
    /** Called from row loops and function calls: raises 57014 once the statement was cancelled or ran past `statement_timeout`. */
    fun tick()
    /** The variables of the PL/pgSQL function that is running (innermost call). */
    fun plFrame(): PlFrame
    fun callFunction(fn: UserFunction, args: List<Any?>): Any?
    fun callSetFunction(fn: UserFunction, args: List<Any?>): List<Array<Any?>>
    /** The `schema.name` of the table or sequence with this oid (for `nextval(regclass)`). */
    fun relationName(oid: Long): String
    /** The text of a `regclass` value in a result: as `psql` shows it (quoted when needed, schema only when not on the search path). */
    fun relationDisplay(oid: Long): String
    fun injectFault(sqlState: String, pattern: String?, times: Int)
    fun clearFaults()
    /** `pg_cancel_backend` / `pg_terminate_backend`: false when no such backend exists. */
    fun cancelBackend(target: Int, terminate: Boolean): Boolean
    /** The channels this session is listening on (committed state: a pending `LISTEN` shows only after its transaction commits). */
    fun listeningChannels(): List<String>
    /** `pg_backend_pid()`. */
    val pid: Int
    /** `set_config(name, value, is_local)`; returns the new value. */
    fun setConfig(name: String, value: String, local: Boolean): String
}

/** A bound (type-checked) expression. [eval] gets the current input row and the statement's parameters. */
internal abstract class Bound(@JvmField val type: PgType) {
    abstract fun eval(row: Array<Any?>, ctx: EvalContext): Any?
    /** True if the expression reads no row, parameter or volatile state, so it can be folded to a constant at bind time. */
    open val constant: Boolean get() = false
    /** The collation text from this expression is ordered by: an explicit `COLLATE`, a column's own, `C` for `name` values, or null for the database default. */
    open val collation: String? get() = if (TypeSupport.unwrap(type) === Name) "C" else null
    /** True when [collation] was written with COLLATE (an explicit collation beats an implicit one, the column's own or the default). */
    open val explicitCollation: Boolean get() = false
}

/** The collation a comparison of [xs] uses: an explicit COLLATE wins over any implicit one, and two different explicit ones are an error (`42P21`), as in PostgreSQL. */
internal fun collationOf(vararg xs: Bound): String? = collationOf(xs.asList())

internal fun collationOf(xs: List<Bound>): String? {
    val explicit = xs.filter { it.explicitCollation }.mapNotNull { it.collation }.distinct()
    if (explicit.size > 1) throw PgException("42P21", "collation mismatch between explicit collations \"${explicit[0]}\" and \"${explicit[1]}\"")
    return explicit.firstOrNull() ?: xs.firstNotNullOfOrNull { it.collation }
}

/** `expr COLLATE name`: the same value, ordered by that collation. */
internal class BCollate(val arg: Bound, private val name: String) : Bound(arg.type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = arg.eval(row, ctx)
    override val constant: Boolean get() = arg.constant
    override val collation: String? get() = name
    override val explicitCollation: Boolean get() = true
}

internal class EvalContext(val params: Array<Any?>, val env: EvalEnv, val outer: List<Array<Any?>> = emptyList(), val cteRows: MutableMap<Any, List<Array<Any?>>> = HashMap()) {
    /** The same context seen from inside a subquery whose enclosing row is [row]. */
    fun withOuter(row: Array<Any?>) = EvalContext(params, env, outer + listOf(row), cteRows)
}

/** A column of an enclosing query's current row, read from inside a (correlated) subquery; [depth] 1 is the directly enclosing query. */
internal class BOuterColumn(val depth: Int, val index: Int, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext) = ctx.outer[ctx.outer.size - depth][index]
}

/** `x op ANY (array)` / `x op ALL (array)` with SQL's three-valued logic. */
internal class BAnyAll(val left: Bound, val array: Bound, val op: String, val all: Boolean, private val element: PgType, private val common: PgType) : Bound(Bool) {
    private val collationAll: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { collationOf(left, array) }          // fixed at bind time, so worked out once
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val x = left.eval(row, ctx) ?: return null
        val arr = array.eval(row, ctx) as List<*>? ?: return null
        if (arr.isEmpty()) return all
        var sawNull = false
        for (e in arr) {
            if (e == null) { sawNull = true; continue }
            val y = BCast.convert(e, element, common, false, ctx.env.session)!!
            val hit = when (op) {
                "~~", "~~*", "!~~", "!~~*" -> Like.matches(x as String, y as String, op.endsWith("*")) != op.startsWith("!")
                "~", "~*", "!~", "!~*" -> Regex.matches(x as String, y as String, op.endsWith("*")) != op.startsWith("!")
                else -> { val c = TypeSupport.compare(x, y, collationAll); when (op) { "=" -> c == 0; "<>", "!=" -> c != 0; "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; else -> c >= 0 } }
            }
            if (!all && hit) return true
            if (all && !hit) return false
        }
        return if (sawNull) null else all
    }
}

internal class BFieldSelect(val arg: Bound, val index: Int, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = (arg.eval(row, ctx) as List<*>?)?.get(index)
}

internal class BDistinct(val left: Bound, val right: Bound, val negated: Boolean) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val a = left.eval(row, ctx); val b = right.eval(row, ctx)
        val same = if (a == null || b == null) a == null && b == null else TypeSupport.compare(a, b) == 0
        return same == negated
    }
}

internal class BBoolTest(val arg: Bound, val value: Boolean?, val negated: Boolean) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = ((arg.eval(row, ctx) as Boolean?) == value) != negated
}

internal class BCase(type: PgType, val whens: List<Pair<Bound, Bound>>, val default: Bound?) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        for ((c, r) in whens) if (c.eval(row, ctx) == true) return r.eval(row, ctx)
        return default?.eval(row, ctx)
    }
}

/** A subquery expression. [run] executes the inner plan with the current row as its outer row. */
internal class BSubquery(type: PgType, private val kind: com.sunbeamforce.lethe.sql.Expr.SubQuery.Kind, private val test: Bound?, private val op: String?, private val common: PgType?, private val innerType: PgType?,
                private val run: (EvalContext) -> List<Array<Any?>>) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val rows = run(ctx.withOuter(row))
        return when (kind) {
            com.sunbeamforce.lethe.sql.Expr.SubQuery.Kind.EXISTS -> rows.isNotEmpty()
            com.sunbeamforce.lethe.sql.Expr.SubQuery.Kind.ARRAY -> rows.map { it[0] }
            com.sunbeamforce.lethe.sql.Expr.SubQuery.Kind.SCALAR -> { if (rows.size > 1) throw PgException("21000", "more than one row returned by a subquery used as an expression"); rows.firstOrNull()?.get(0) }
            else -> quantified(rows, row, ctx)
        }
    }

    private fun quantified(rows: List<Array<Any?>>, row: Array<Any?>, ctx: EvalContext): Any? {
        val x = test!!.eval(row, ctx)
        val all = kind == com.sunbeamforce.lethe.sql.Expr.SubQuery.Kind.ALL
        if (rows.isEmpty()) return all                              // ANY over nothing is false, ALL over nothing is true
        if (x == null) return null
        var sawNull = false
        for (r in rows) {
            val y = r[0]?.let { BCast.convert(it, innerType!!, common!!, false, ctx.env.session) }
            if (y == null) { sawNull = true; continue }
            val c = TypeSupport.compare(x, y, test?.collation)
            val hit = when (op) { "=" -> c == 0; "<>", "!=" -> c != 0; "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; else -> c >= 0 }
            if (!all && hit) return true
            if (all && !hit) return false
        }
        return if (sawNull) null else all
    }
}

internal class BConst(val value: Any?, type: PgType, val untyped: Boolean = false) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext) = value
    override val constant get() = true
}

internal class BColumn(val index: Int, type: PgType, val label: String, private val columnCollation: String? = null) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext) = row[index]
    override val collation: String? get() = columnCollation ?: super.collation
}

/** `$n`. [type] is the inferred type; until the analyzer coerces it, it is [UnknownType] and the value arrives as text. */
internal class BParam(val number: Int, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext) = ctx.params[number - 1]
}

internal class BCall(type: PgType, val args: List<Bound>, private val strict: Boolean, val name: String, private val impl: (Array<Any?>, EvalContext) -> Any?) : Bound(type) {
    /** A text result takes the collation of its arguments (an explicit one first), as PostgreSQL derives it. */
    override val collation: String? get() = if (TypeSupport.isTextLike(type)) collationOf(args) ?: super.collation else super.collation
    override val explicitCollation: Boolean get() = TypeSupport.isTextLike(type) && args.any { it.explicitCollation }
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val a = arrayOfNulls<Any?>(args.size)
        for (i in args.indices) { a[i] = args[i].eval(row, ctx); if (strict && a[i] == null) return null }
        ctx.env.tick()
        return impl(a, ctx)
    }
}

internal class BCast(val arg: Bound, private val from: PgType, type: PgType, private val assignment: Boolean = false) : Bound(type) {
    override val collation: String? get() = if (TypeSupport.isTextLike(type)) arg.collation ?: super.collation else super.collation
    override val explicitCollation: Boolean get() = TypeSupport.isTextLike(type) && arg.explicitCollation
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val v = arg.eval(row, ctx) ?: return null
        return convert(v, from, type, assignment, ctx.env.session)
    }
    companion object {
        /** Converts [v] between engine types. [assignment] selects the INSERT/UPDATE rule for varchar(n) and char(n) (error on overflow). */
        fun convert(v: Any, from: PgType, to: PgType, assignment: Boolean, session: Session): Any? {
            if (assignment && to is LimitedText) return to.assign(if (from === Text || from is LimitedText) v as String else Casts.cast(v, from, Text, session) as String)
            if (to is NumericType && from is NumericType) return to.coerce(v as PgNumeric)
            if (to is BitType || to is VarbitType) {
                val bits = if (from is BitType || from is VarbitType) v as PgBits else if (from === UnknownType || TypeSupport.isTextLike(from)) PgBits.parseInput(v as String) else Casts.cast(v, from, to, session) as PgBits
                return BitSupport.fit(bits, to, assignment)
            }
            if (from === to) return v
            if (from === UnknownType) return to.parse(v as String, session)
            return Casts.cast(v, from, to, session)
        }
    }
}

internal class BAnd(val args: List<Bound>) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        var sawNull = false
        for (a in args) { val v = a.eval(row, ctx) as Boolean?; if (v == null) sawNull = true else if (!v) return false }
        return if (sawNull) null else true
    }
}
internal class BOr(val args: List<Bound>) : Bound(Bool) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        var sawNull = false
        for (a in args) { val v = a.eval(row, ctx) as Boolean?; if (v == null) sawNull = true else if (v) return true }
        return if (sawNull) null else false
    }
}
internal class BNot(val arg: Bound) : Bound(Bool) { override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = (arg.eval(row, ctx) as Boolean?)?.not() }
internal class BIsNull(val arg: Bound, val negated: Boolean) : Bound(Bool) { override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = (arg.eval(row, ctx) == null) != negated }
internal class BCoalesce(type: PgType, val args: List<Bound>) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? { for (a in args) { val v = a.eval(row, ctx); if (v != null) return v }; return null }
}
internal class BIn(val arg: Bound, val values: List<Bound>, val negated: Boolean) : Bound(Bool) {
    private val collations: List<String?> by lazy(LazyThreadSafetyMode.PUBLICATION) { values.map { collationOf(arg, it) } }          // fixed at bind time, so worked out once
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? {
        val x = arg.eval(row, ctx) ?: return null
        var sawNull = false
        for ((i, v) in values.withIndex()) { val y = v.eval(row, ctx); if (y == null) sawNull = true else if (TypeSupport.compare(x, y, collations[i]) == 0) return !negated }
        return if (sawNull) null else negated
    }
}

/** Arithmetic and comparison implementations by operand type. */
internal object Arithmetic {
    private fun overflow(type: String): Nothing = throw PgException.outOfRange(type)

    fun add(t: PgType, a: Any, b: Any): Any = when (t) {
        Int2 -> checked16((a as Short) + (b as Short)); Int4 -> toInt32((a as Int).toLong() + (b as Int)); Int8 -> try { Math.addExact(a as Long, b as Long) } catch (e: ArithmeticException) { overflow("bigint") }
        Float4 -> f4((a as Float) + (b as Float)); Float8 -> f8((a as Double) + (b as Double)); else -> num(a, b) { x, y -> x.add(y) }
    }
    fun sub(t: PgType, a: Any, b: Any): Any = when (t) {
        Int2 -> checked16((a as Short) - (b as Short)); Int4 -> toInt32((a as Int).toLong() - (b as Int)); Int8 -> try { Math.subtractExact(a as Long, b as Long) } catch (e: ArithmeticException) { overflow("bigint") }
        Float4 -> f4((a as Float) - (b as Float)); Float8 -> f8((a as Double) - (b as Double)); else -> num(a, b) { x, y -> x.subtract(y) }
    }
    fun mul(t: PgType, a: Any, b: Any): Any = when (t) {
        Int2 -> checked16((a as Short) * (b as Short)); Int4 -> toInt32((a as Int).toLong() * (b as Int)); Int8 -> try { Math.multiplyExact(a as Long, b as Long) } catch (e: ArithmeticException) { overflow("bigint") }
        Float4 -> f4((a as Float) * (b as Float)); Float8 -> f8((a as Double) * (b as Double)); else -> num(a, b) { x, y -> x.multiply(y) }
    }
    fun div(t: PgType, a: Any, b: Any): Any = when (t) {
        Int2 -> { val y = b as Short; if (y.toInt() == 0) throw PgException.divisionByZero(); checked16((a as Short) / y) }
        Int4 -> { val y = b as Int; if (y == 0) throw PgException.divisionByZero(); toInt32((a as Int).toLong() / y) }
        Int8 -> { val y = b as Long; if (y == 0L) throw PgException.divisionByZero(); if (a as Long == Long.MIN_VALUE && y == -1L) overflow("bigint"); a / y }
        Float4 -> { val y = b as Float; if (y == 0f) throw PgException.divisionByZero(); f4((a as Float) / y) }
        Float8 -> { val y = b as Double; if (y == 0.0) throw PgException.divisionByZero(); f8((a as Double) / y) }
        else -> numDiv(a as PgNumeric, b as PgNumeric)
    }
    fun mod(t: PgType, a: Any, b: Any): Any = when (t) {
        Int2 -> { val y = (b as Short).toInt(); if (y == 0) throw PgException.divisionByZero(); ((a as Short).toInt() % y).toShort() }
        Int4 -> { val y = b as Int; if (y == 0) throw PgException.divisionByZero(); if (y == -1) 0 else (a as Int) % y }
        Int8 -> { val y = b as Long; if (y == 0L) throw PgException.divisionByZero(); if (y == -1L) 0L else (a as Long) % y }
        else -> numMod(a as PgNumeric, b as PgNumeric)
    }
    fun neg(t: PgType, a: Any): Any = when (t) {
        Int2 -> checked16(-(a as Short).toInt()); Int4 -> toInt32(-(a as Int).toLong()); Int8 -> if (a as Long == Long.MIN_VALUE) overflow("bigint") else -a
        Float4 -> -(a as Float); Float8 -> -(a as Double)
        else -> when (val n = a as PgNumeric) { is PgNumeric.Finite -> PgNumeric.Finite(n.value.negate()); PgNumeric.PositiveInfinity -> PgNumeric.NegativeInfinity; PgNumeric.NegativeInfinity -> PgNumeric.PositiveInfinity; PgNumeric.NaN -> n }
    }

    private fun checked16(v: Int): Short = if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) overflow("smallint") else v.toShort()
    private fun f4(v: Float): Float { if (v.isInfinite()) throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "value out of range: overflow"); return v }
    private fun f8(v: Double): Double { if (v.isInfinite()) throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "value out of range: overflow"); return v }

    private inline fun num(a: Any, b: Any, f: (BigDecimal, BigDecimal) -> BigDecimal): PgNumeric {
        val x = a as PgNumeric; val y = b as PgNumeric
        if (x !is PgNumeric.Finite || y !is PgNumeric.Finite) return special(x, y)
        return PgNumeric.Finite(f(x.value, y.value))
    }
    private fun special(x: PgNumeric, y: PgNumeric): PgNumeric =
        if (x === PgNumeric.NaN || y === PgNumeric.NaN) PgNumeric.NaN else throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "arithmetic on numeric infinity is not supported yet")

    internal fun numDiv(x: PgNumeric, y: PgNumeric): PgNumeric {
        if (x !is PgNumeric.Finite || y !is PgNumeric.Finite) return special(x, y)
        if (y.value.signum() == 0) throw PgException.divisionByZero()
        if (x.value.signum() == 0) return PgNumeric.Finite(BigDecimal.ZERO.setScale(divScale(x.value, y.value)))
        return PgNumeric.Finite(x.value.divide(y.value, divScale(x.value, y.value), RoundingMode.HALF_UP))
    }

    internal fun numMod(x: PgNumeric, y: PgNumeric): PgNumeric {
        if (x !is PgNumeric.Finite || y !is PgNumeric.Finite) return special(x, y)
        if (y.value.signum() == 0) throw PgException.divisionByZero()
        return PgNumeric.Finite(x.value.remainder(y.value).let { if (it.scale() < maxOf(x.value.scale(), y.value.scale())) it.setScale(maxOf(x.value.scale(), y.value.scale())) else it })
    }

    /** Weight (in base-10000 digits) and leading base-10000 digit of a non-zero decimal. */
    private fun weightAndFirst(d: BigDecimal): Pair<Int, Int> {
        if (d.signum() == 0) return 0 to 0
        val e = d.precision() - d.scale() - 1
        val w = Math.floorDiv(e, 4)
        val first = d.abs().movePointLeft(4 * w).toBigInteger().toInt()
        return w to first
    }

    /** Display scale of a numeric quotient: at least 16 significant digits, never below either input's scale. */
    fun divScale(a: BigDecimal, b: BigDecimal): Int {
        val (w1, f1) = weightAndFirst(a); val (w2, f2) = weightAndFirst(b)
        var qweight = w1 - w2
        if (f1 <= f2) qweight--
        var rscale = 16 - qweight * 4
        rscale = maxOf(rscale, a.scale(), b.scale(), 0)
        return minOf(rscale, 1000)
    }
}

private fun toInt32(v: Long): Int = if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) throw PgException.outOfRange("integer") else v.toInt()
