// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal

/** Accumulates the values of one aggregate for one group. */
internal interface Accumulator { fun add(args: Array<Any?>); fun result(): Any? }

/** A resolved aggregate call: its (coerced) argument expressions, result type and a factory for per-group accumulators. */
internal class AggSpec(val name: String, val args: List<Bound>, val distinct: Boolean, val type: PgType, private val make: () -> Accumulator) {
    /** `FILTER (WHERE ...)`: only rows for which it is true are aggregated. */
    var filter: Bound? = null
    /** `ORDER BY` inside the call: expression, descending, nulls first. */
    var order: List<Triple<Bound, Boolean, Boolean>> = emptyList()

    /** What to feed the accumulator for [row]: the arguments followed by the ordering keys, or null when the FILTER rejects the row. */
    fun input(row: Array<Any?>, ctx: EvalContext): Array<Any?>? {
        if (filter != null && filter!!.eval(row, ctx) != true) return null
        return Array(args.size + order.size) { if (it < args.size) args[it].eval(row, ctx) else order[it - args.size].first.eval(row, ctx) }
    }

    fun newAccumulator(): Accumulator {
        var inner = make()
        if (order.isNotEmpty()) inner = Sorted(inner, order, args.size)
        if (!distinct) return inner
        val seen = HashSet<List<Any?>>(); val n = args.size; val target = inner
        return object : Accumulator {
            override fun add(args: Array<Any?>) { val a = args.copyOf(n); if (a.any { it == null } || seen.add(a.map { TypeSupport.key(it) })) target.add(args) }
            override fun result() = target.result()
        }
    }

    /** `agg(x ORDER BY k)`: collects the rows, then feeds the real accumulator in key order (stable). */
    private class Sorted(val inner: Accumulator, val order: List<Triple<Bound, Boolean, Boolean>>, val nargs: Int) : Accumulator {
        val rows = ArrayList<Array<Any?>>()
        override fun add(args: Array<Any?>) { rows += args }
        override fun result(): Any? {
            val cmp = Comparator<Array<Any?>> { x, y ->
                for ((i, o) in order.withIndex()) {
                    val a = x[nargs + i]; val b = y[nargs + i]
                    val nullsFirst = o.third
                    val c = when { a == null && b == null -> 0; a == null -> if (nullsFirst) -1 else 1; b == null -> if (nullsFirst) 1 else -1; else -> TypeSupport.compare(a, b, o.first.collation).let { if (o.second) -it else it } }
                    if (c != 0) return@Comparator c
                }
                0
            }
            for (r in rows.sortedWith(cmp)) inner.add(r.copyOf(nargs))
            return inner.result()
        }
    }
}

internal object Aggregates {
    val names = setOf("count", "sum", "avg", "min", "max", "bool_and", "bool_or", "every", "string_agg", "xmlagg", "array_agg", "jsonb_agg", "json_agg", "jsonb_object_agg", "json_object_agg", "range_agg", "range_intersect_agg") + StatAggregates.names

    /** The types `min` and `max` exist for: numbers, text, dates and times, intervals, oids, enums and arrays of those. */
    private fun minMaxType(t: PgType): Boolean = when {
        t is DomainType -> minMaxType(t.base)
        t is ArrayType -> minMaxType(t.element)
        t is EnumType -> true
        t === Inet || t === Cidr -> true
        (t === Bytea || t is RecordType) && PostgresVersion.default.major >= 18 -> true          // min and max of bytea and of a composite value are new in PostgreSQL 18
        TypeSupport.isNumberLike(t) || TypeSupport.isTextLike(t) -> true
        t === Date || t === Time || t === TimeTz || t === Money || t === PgLsn || t === Xid8 || t === Timestamp || t === Timestamptz || t === Interval || t === Oid || t === RegClass -> true
        else -> false
    }

    fun isAggregate(name: String) = name in names || PlScopes.session.get()?.db?.anyAggregateNamed(name) == true

    /**
     * An ordered-set or hypothetical-set aggregate called without WITHIN GROUP: the server finds the aggregate by its signature and says so (42809); a call that fits no
     * signature (`mode()`, `percentile_cont(0.5)`) is an undefined function.
     */
    internal fun requireWithinGroup(name: String, argCount: Int) {
        val orderedSet = when (name) { "mode" -> argCount == 1; "percentile_cont", "percentile_disc" -> argCount == 2; "rank", "dense_rank", "percent_rank", "cume_dist" -> argCount >= 1; else -> false }
        if (orderedSet) throw PgException("42809", "WITHIN GROUP is required for ordered-set aggregate $name")
    }

    private fun noFunction(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    fun resolve(a: Analyzer, name: String, args: List<Bound>, star: Boolean, distinct: Boolean): AggSpec {
        UserAggregates.resolve(a, name, args, star, distinct)?.let { return it }
        requireWithinGroup(name, args.size)          // only calls without WITHIN GROUP get here
        if (distinct) args.forEach { requireEquality(it.type) }
        if (name == "count") {
            if (star) return AggSpec(name, emptyList(), false, Int8) { Count(true) }
            if (args.size != 1) noFunction(name, args)
            return AggSpec(name, listOf(a.defaultType(args[0])), distinct, Int8) { Count(false) }
        }
        if (star) throw PgException(SqlState.SYNTAX_ERROR, "$name(*) must be used to call a parameterless aggregate function")
        StatAggregates.resolve(a, name, args, distinct)?.let { return it }
        when (name) {
            "sum", "avg" -> {
                if (args.size != 1) noFunction(name, args)
                val x = if (args[0].type === UnknownType) a.coerce(args[0], NumericType.UNCONSTRAINED) else args[0]
                val t = x.type
                if (t === Interval) return AggSpec(name, listOf(x), distinct, Interval) { IntervalSum(name == "avg") }
                if (t === Money && name == "sum") return AggSpec(name, listOf(x), distinct, Money) { MoneySum() }
                if (!TypeSupport.isNumberLike(t)) noFunction(name, args)
                return when {
                    name == "sum" && (t === Int2 || t === Int4) -> AggSpec(name, listOf(x), distinct, Int8) { SumInt() }
                    name == "sum" && (t === Int8 || t is NumericType) -> AggSpec(name, listOf(x), distinct, NumericType.UNCONSTRAINED) { SumNumeric(t === Int8, false) }
                    name == "sum" && t === Float4 -> AggSpec(name, listOf(x), distinct, Float4) { SumFloat(true) }
                    name == "sum" -> AggSpec(name, listOf(x), distinct, Float8) { SumFloat(false) }
                    TypeSupport.isFloat(t) -> AggSpec(name, listOf(x), distinct, Float8) { AvgFloat(t === Float4) }
                    else -> AggSpec(name, listOf(x), distinct, NumericType.UNCONSTRAINED) { SumNumeric(t !is NumericType, true) }
                }
            }
            "min", "max" -> {
                if (args.size != 1) noFunction(name, args)
                val x = a.defaultType(args[0])
                if (!minMaxType(x.type)) noFunction(name, args)
                return AggSpec(name, listOf(x), distinct, x.type) { MinMax(name == "max", x.collation) }
            }
            "range_agg", "range_intersect_agg" -> {
                if (args.size != 1) noFunction(name, args)
                val t = args[0].type
                val mt = (t as? MultiRangeType) ?: (t as? RangeType)?.multirange ?: noFunction(name, args)
                val resultType: PgType = if (name == "range_agg" || t is MultiRangeType) mt else t
                return AggSpec(name, listOf(args[0]), distinct, resultType) { RangeAgg(name == "range_agg", mt, t is MultiRangeType) }
            }
            "bool_and", "bool_or", "every" -> {
                if (args.size != 1) noFunction(name, args)
                if (args[0].type !== Bool && args[0].type !== UnknownType) noFunction(name, args)
                return AggSpec(name, listOf(a.coerce(args[0], Bool)), distinct, Bool) { BoolAgg(name == "bool_or") }
            }
            "array_agg" -> {
                if (args.size != 1) noFunction(name, args)
                if (args[0].type === UnknownType) throw PgException("42725", "function array_agg(unknown) is not unique")
                val x = a.defaultType(args[0])
                return AggSpec(name, listOf(x), distinct, if (x.type is ArrayType) x.type else ArrayType(x.type)) { ArrayAgg(x.type is ArrayType) }
            }
            "jsonb_agg", "json_agg" -> {
                if (args.size != 1) noFunction(name, args)
                val x = a.defaultType(args[0]); val session = a.session; val result = if (name == "json_agg") JsonType else Jsonb
                return AggSpec(name, listOf(x), distinct, result) { JsonAgg(x.type, session, result) }
            }
            "jsonb_object_agg", "json_object_agg" -> {
                if (args.size != 2) noFunction(name, args)
                val k = a.defaultType(args[0]); val v = a.defaultType(args[1]); val session = a.session; val result = if (name == "json_object_agg") JsonType else Jsonb
                return AggSpec(name, listOf(k, v), distinct, result) { JsonObjectAgg(k.type, v.type, session, result) }
            }
            "xmlagg" -> { if (args.size != 1) noFunction(name, args); return AggSpec(name, listOf(a.coerce(args[0], Xml)), distinct, Xml) { XmlAgg() } }
            "string_agg" -> {
                if (args.size != 2) noFunction(name, args)
                if (args[0].type === Bytea) return AggSpec(name, listOf(args[0], a.coerce(args[1], Bytea)), distinct, Bytea) { BytesAgg() }
                return AggSpec(name, listOf(a.coerce(args[0], Text), a.coerce(args[1], Text)), distinct, Text) { StringAgg() }
            }
        }
        noFunction(name, args)
    }

    /** `jsonb_agg` / `json_agg`: a JSON array of every value (nulls included); null for no rows. */
    private class JsonAgg(val type: PgType, val session: Session, val result: PgType) : Accumulator {
        val values = ArrayList<com.sunbeamforce.lethe.sql.Json>()
        val texts = ArrayList<String>()
        override fun add(args: Array<Any?>) { if (result === JsonType) texts += JsonOps.jsonElementText(args[0], type, session) else values += JsonOps.toJson(args[0], type, session) }
        // arrays and rows are followed by a line break in `json_agg` output, as in the server
        override fun result(): Any? = if (result === JsonType) { if (texts.isEmpty()) null else texts.joinToString(if (type is ArrayType || type is RecordType) ", \n " else ", ", "[", "]") } else if (values.isEmpty()) null else JsonbValue(Jsonb.normalize(com.sunbeamforce.lethe.sql.Json.Arr(values.toList())))
    }

    /** `jsonb_object_agg` / `json_object_agg`: a JSON object from key and value pairs (a later repeated key wins in jsonb). */
    private class JsonObjectAgg(val keyType: PgType, val valueType: PgType, val session: Session, val result: PgType) : Accumulator {
        val map = LinkedHashMap<String, com.sunbeamforce.lethe.sql.Json>()
        val pairs = ArrayList<Pair<String, String>>()          // json keeps repeated keys and prints each value as it is
        override fun add(args: Array<Any?>) {
            val k = args[0] ?: throw PgException("22004", "field name must not be null")
            val key = JsonOps.toJson(k, keyType, session).let { (it as? com.sunbeamforce.lethe.sql.Json.Str)?.value ?: Jsonb.normalize(it) }
            if (result === JsonType) pairs += key to JsonOps.jsonElementText(args[1], valueType, session)
            else map[key] = JsonOps.toJson(args[1], valueType, session)
        }
        override fun result(): Any? = if (result === JsonType) { if (pairs.isEmpty()) null else pairs.joinToString(", ", "{ ", " }") { (k, v) -> Jsonb.normalize(com.sunbeamforce.lethe.sql.Json.Str(k)) + " : " + v } }
            else if (map.isEmpty()) null else JsonbValue(Jsonb.normalize(com.sunbeamforce.lethe.sql.Json.Obj(map.toMap())))
    }

    /** `array_agg`: every value, nulls included; null for no rows. */
    private class ArrayAgg(val ofArrays: Boolean) : Accumulator {
        val values = ArrayList<Any?>()
        override fun add(args: Array<Any?>) { values += args[0] }
        @Suppress("UNCHECKED_CAST")
        override fun result(): Any? = if (values.isEmpty()) null else if (ofArrays) ArrayFunctions.stack(values.map { it as List<Any?>? }, "cannot accumulate null arrays", "cannot accumulate arrays of different dimensionality") else values.toList()
    }

    private class Count(val star: Boolean) : Accumulator {
        var n = 0L
        override fun add(args: Array<Any?>) { if (star || args[0] != null) n++ }
        override fun result(): Any? = n
    }

    private class SumInt : Accumulator {
        var sum = 0L; var any = false
        override fun add(args: Array<Any?>) { val v = args[0] ?: return; any = true; sum = try { Math.addExact(sum, (v as Number).toLong()) } catch (e: ArithmeticException) { throw PgException.outOfRange("bigint") } }
        override fun result(): Any? = if (any) sum else null
    }

    private class SumNumeric(val fromInt: Boolean, val average: Boolean) : Accumulator {
        var sum = BigDecimal.ZERO; var n = 0L; var nan = false
        override fun add(args: Array<Any?>) {
            val v = args[0] ?: return; n++
            if (fromInt) sum = sum.add(BigDecimal((v as Number).toLong()))
            else when (val x = v as PgNumeric) { is PgNumeric.Finite -> sum = sum.add(x.value); PgNumeric.NaN -> nan = true; else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "aggregating numeric infinity is not supported yet") }
        }
        override fun result(): Any? = when {
            n == 0L -> null
            nan -> PgNumeric.NaN
            average -> PgNumeric.Finite(sum.divide(BigDecimal(n), Arithmetic.divScale(sum, BigDecimal(n)), java.math.RoundingMode.HALF_UP))
            else -> PgNumeric.Finite(sum)
        }
    }

    private class SumFloat(val single: Boolean) : Accumulator {
        var sum = 0.0; var any = false
        override fun add(args: Array<Any?>) { val v = args[0] ?: return; any = true; sum = if (single) (sum.toFloat() + (v as Float)).toDouble() else sum + (v as Double) }
        override fun result(): Any? = if (!any) null else if (single) sum.toFloat() else sum
    }

    private class AvgFloat(val single: Boolean) : Accumulator {
        var sum = 0.0; var n = 0L
        override fun add(args: Array<Any?>) { val v = args[0] ?: return; n++; sum += if (single) (v as Float).toDouble() else v as Double }
        override fun result(): Any? = if (n == 0L) null else sum / n
    }

    private class MinMax(val max: Boolean, val collation: String? = null) : Accumulator {
        var best: Any? = null
        override fun add(args: Array<Any?>) { val v = args[0] ?: return; val b = best; if (b == null || (TypeSupport.compare(v, b, collation).let { if (max) it > 0 else it < 0 })) best = v }
        override fun result() = best
    }

    private class BoolAgg(val or: Boolean) : Accumulator {
        var state: Boolean? = null
        override fun add(args: Array<Any?>) { val v = args[0] as Boolean? ?: return; state = if (state == null) v else if (or) state!! || v else state!! && v }
        override fun result() = state
    }

    private class RangeAgg(val union: Boolean, val mt: MultiRangeType, val multiInput: Boolean) : Accumulator {
        val ranges = ArrayList<PgRange>(); var acc: PgMultiRange? = null; var seen = false
        override fun add(args: Array<Any?>) {
            val v = args[0] ?: return
            val m = if (multiInput) v as PgMultiRange else mt.make(listOf(v as PgRange))
            seen = true
            if (union) ranges += m.ranges
            else acc = acc?.let { cur -> mt.make(cur.ranges.flatMap { a -> m.ranges.map { b -> RangeFunctions.intersect(mt.range, a, b) } }) } ?: m
        }
        override fun result(): Any? = when {
            union -> if (!seen) null else mt.make(ranges)
            !seen -> null
            multiInput -> acc
            else -> acc!!.ranges.firstOrNull() ?: PgRange.EMPTY
        }
    }

    private class MoneySum : Accumulator {
        var sum = 0L; var any = false
        override fun add(args: Array<Any?>) { val v = args[0] as Long? ?: return; any = true; sum = try { Math.addExact(sum, v) } catch (e: ArithmeticException) { throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "money out of range") } }
        override fun result(): Any? = if (any) sum else null
    }

    private class BytesAgg : Accumulator {
        val out = java.io.ByteArrayOutputStream(); var any = false
        override fun add(args: Array<Any?>) { val v = args[0] as ByteArray? ?: return; if (any) (args[1] as ByteArray?)?.let { out.write(it) }; out.write(v); any = true }
        override fun result(): Any? = if (any) out.toByteArray() else null
    }

    /** `sum` and `avg` of intervals: the months, days and time parts add separately; the average divides as `interval / n` does. */
    private class IntervalSum(val avg: Boolean) : Accumulator {
        var months = 0L; var days = 0L; var micros = 0L; var n = 0L
        override fun add(args: Array<Any?>) { val v = args[0] as PgInterval? ?: return; months += v.months; days += v.days; micros += v.micros; n++ }
        override fun result(): Any? = if (n == 0L) null else PgInterval(months.toInt(), days.toInt(), micros).let { if (avg) StatAggregates.intervalScale(it, n.toDouble(), true) else it }
    }

    private class XmlAgg : Accumulator {
        val sb = StringBuilder(); var any = false
        override fun add(args: Array<Any?>) { val v = args[0] as PgXml? ?: return; sb.append(v.text); any = true }
        override fun result(): Any? = if (any) PgXml(sb.toString()) else null
    }

    private class StringAgg : Accumulator {
        val sb = StringBuilder(); var any = false
        override fun add(args: Array<Any?>) { val v = args[0] as String? ?: return; if (any) sb.append(args[1] as String? ?: ""); sb.append(v); any = true }
        override fun result(): Any? = if (any) sb.toString() else null
    }
}
