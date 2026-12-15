// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.engine.GeometryFunctions
import java.time.Instant
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Explicit casts (`x::type`) between the types implemented so far. A pair that is not listed answers SQLSTATE 42846 (cannot cast), as Postgres does for
 * a missing cast; a pair Postgres supports but Lethe does not yet answers 0A000.
 */
internal object Casts {
    /** The cast result; null is SQL NULL (Postgres returns NULL when casting an infinite timestamp to time). */
    public fun cast(value: Any, from: PgType, to: PgType, session: Session = Session.DEFAULT): Any? {
        if (from === Inet || from === Cidr) {
            if (to === Text || to === Name) return NetOps.show(value as PgInet)
            if (to is LimitedText) return castToLimited(NetOps.show(value as PgInet), Text, to, session)
            if (to === Cidr && from === Inet) return NetOps.network(value as PgInet)
            if (to === Inet && from === Cidr) return value
        }
        if (to is RegObjType) return when (from) {
            Int2 -> to.parse(((value as Short).toLong() and 0xFFFFFFFFL).toString(), session)
            Int4 -> to.parse(((value as Int).toLong() and 0xFFFFFFFFL).toString(), session)
            Int8, Oid -> to.parse((value as Long).toString(), session)
            Text, UnknownType -> to.parse(value as String, session)
            is RegObjType -> if (from === to) value else noCast(from, to)
            else -> noCast(from, to)
        }
        if (from is RegObjType && (to === Oid || to === Int8 || to === Int4)) return (value as PgReg).oid.let { if (to === Int4) it.toInt() else it }
        if ((from === LtreeType || from === LqueryType || from === LtxtqueryType) && TypeSupport.isTextLike(to)) return cast(value.toString(), Text, to, session)
        if ((to === LtreeType || to === LqueryType || to === LtxtqueryType) && TypeSupport.isTextLike(from)) return to.parse(value as String, session)
        if (to === Xml && (TypeSupport.isTextLike(from) || from === UnknownType)) return XmlCodec.parseContent(value as String)
        if (from === Xml && TypeSupport.isTextLike(to)) return cast((value as PgXml).text, Text, to, session)
        if (from is GeoType && to is GeoType) return GeometryFunctions.cast(from, to, value) ?: noCast(from, to)
        if (from === Xid8 && to === Xid) return (value as PgU64).v and 0xFFFFFFFFL
        if (from === TimeTz && to === Time) return PgTime((value as PgTimeTz).micros)
        if (from === Time && to === TimeTz) return PgTimeTz((value as PgTime).micros, TimeTz.sessionOffset(session))
        if (from === Timestamptz && to === TimeTz) {
            val utc = (value as PgTimestamp).micros
            val local = Timestamptz.toLocal(utc, session.timeZone)
            return PgTimeTz(Math.floorMod(local, Temporal.USECS_PER_DAY), session.timeZone.rules.getOffset(Instant.ofEpochSecond(Math.floorDiv(utc, 1_000_000L) + Temporal.EPOCH_DAYS * 86_400L)).totalSeconds)
        }
        if ((from is BitType || from is VarbitType) && !(to is BitType || to is VarbitType)) {
            val b = value as PgBits
            when {
                to === Int4 -> return (0 until b.length).fold(0L) { acc, i -> (acc shl 1) or b.bit(i).toLong() }.let { if (b.length > 32) (it and 0xFFFFFFFFL).toInt() else it.toInt() }
                to === Int8 -> return (0 until b.length).fold(0L) { acc, i -> (acc shl 1) or b.bit(i).toLong() }
                to === Text || to === Name -> return b.toString()
            }
        }
        if ((to is BitType || to is VarbitType) && (from === Int4 || from === Int8 || from === Int2)) return BitSupport.fit(PgBits.fromLong((value as Number).toLong(), (to as? BitType)?.limit ?: (to as VarbitType).limit ?: if (to is BitType) 1 else (if (from === Int8) 64 else 32)), to, false)
        if (from is RangeType && to === from.multirange) return to.make(listOf(value as PgRange))
        if (from === MacAddr && to === MacAddr8) return (value as PgMac).bytes.let { b -> PgMac(byteArrayOf(b[0], b[1], b[2], 0xff.toByte(), 0xfe.toByte(), b[3], b[4], b[5])) }
        if (from === MacAddr8 && to === MacAddr) return (value as PgMac).bytes.let { b -> if (b[3] != 0xff.toByte() || b[4] != 0xfe.toByte()) throw PgException("22003", "macaddr8 data out of range to convert to macaddr").withDetail("Only addresses that have FF and FE as values in the 4th and 5th bytes from the left, for example xx:xx:xx:ff:fe:xx:xx:xx, are eligible to be converted from macaddr8 to macaddr.") else PgMac(byteArrayOf(b[0], b[1], b[2], b[5], b[6], b[7])) }
        if (from === Money && to is NumericType) return PgNumeric.Finite(BigDecimal.valueOf(value as Long, 2)).let { to.coerce(it) }
        if (to === Money && (from === Int4 || from === Int8 || from is NumericType)) {
            val d = when (from) { Int4, Int8 -> BigDecimal.valueOf((value as Number).toLong()); else -> (value as PgNumeric as? PgNumeric.Finite)?.value ?: throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "cannot convert NaN to money") }
            val c = d.setScale(2, RoundingMode.HALF_UP).movePointRight(2)
            if (c > BigDecimal(Long.MAX_VALUE) || c < BigDecimal(Long.MIN_VALUE)) throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "money out of range")
            return c.toLong()
        }
        if (from === Jsonb && (to is NumericType || to === Int2 || to === Int4 || to === Int8 || to === Float4 || to === Float8 || to === Bool)) return jsonbScalar(value as JsonbValue, to, session)
        if (from is RecordType && to is RecordType && to.typeName == null && to.fields.isEmpty()) return value          // to plain `record`: nothing to do
        if (to is LimitedText) return castToLimited(value, from, to, session)
        if (to is NumericType) return numericTarget(value, from, to)
        if (from === to) return value
        if (from is RecordType && to is RecordType && from.fields.size == to.fields.size) return (value as List<*>).mapIndexed { i, e -> e?.let { cast(it, from.fields[i].second, to.fields[i].second, session) } }
        if (to is VectorType && from !is VectorType && from is ArrayType) noCast(from, to)          // an array does not become an int2vector
        if (from is ArrayType && to is ArrayType) return ArrayValues.map(value as List<*>) { e -> e?.let { cast(it, from.element, to.element, session) } }      // element by element
        if (to === Oid || to === RegClass) return when (from) { Int2 -> (value as Short).toLong() and 0xFFFFFFFFL; Int4 -> (value as Int).toLong() and 0xFFFFFFFFL; Int8 -> value as Long; Oid, RegClass -> value; Text, UnknownType -> to.parse(value as String, session); else -> noCast(from, to) }
        if ((from === Oid || from === RegClass) && (to === Int8 || to === Int4)) return if (to === Int8) value else (value as Long).toInt()
        if (to === Text) return textOf(value, from, session)
        if (from === Text || from is VarcharType || from is CharType || from === Name) return to.parse((value as String).let { if (from is CharType) it.trimEnd() else it }, session)          // any string type converts through the target's text input
        return when (to) {
            Int2 -> toInteger(value, from, Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong(), "smallint").toShort()
            Int4 -> if (from === Bool) (if (value as Boolean) 1 else 0) else toInteger(value, from, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(), "integer").toInt()
            Int8 -> toInteger(value, from, Long.MIN_VALUE, Long.MAX_VALUE, "bigint")
            Float8 -> toDouble(value, from)
            Float4 -> toFloat(value, from)
            Bool -> if (from === Int4) (value as Int) != 0 else noCast(from, to)
            Jsonb -> if (from === JsonType) Jsonb.parse(value as String, session) else noCast(from, to)
            JsonType -> if (from === Jsonb) (value as JsonbValue).text else noCast(from, to)
            Date, Time, Timestamp, Timestamptz, Interval -> TemporalCasts.cast(value, from, to, session)
            else -> noCast(from, to)
        }
    }

    /** `jsonb` to a number or `boolean`: only a JSON number (or boolean) converts. */
    private fun jsonbScalar(v: JsonbValue, to: PgType, session: Session): Any {
        val j = v.json
        fun bad(): Nothing = throw PgException("22023", "cannot cast jsonb ${when (j) { is com.sunbeamforce.lethe.sql.Json.Obj -> "object"; is com.sunbeamforce.lethe.sql.Json.Arr -> "array"; is com.sunbeamforce.lethe.sql.Json.Str -> "string"; is com.sunbeamforce.lethe.sql.Json.Num -> "numeric"; is com.sunbeamforce.lethe.sql.Json.Bool -> "boolean"; else -> "null" }} to type ${TypeSupport.display(to)}")
        if (to === Bool) return (j as? com.sunbeamforce.lethe.sql.Json.Bool)?.value ?: bad()
        val n = (j as? com.sunbeamforce.lethe.sql.Json.Num) ?: bad()
        return cast(NumericType.parseText(n.text), NumericType.UNCONSTRAINED, to, session)!!
    }

    private fun noCast(from: PgType, to: PgType): Nothing = throw PgException(SqlState.CANNOT_COERCE, "cannot cast type ${from.name} to ${to.name}")

    private fun textOf(value: Any, from: PgType, session: Session): String = when (from) {
        Bool -> if (value as Boolean) "true" else "false"     // casts print the words, unlike boolout's t/f
        else -> from.format(value, session)
    }

    private fun castToLimited(value: Any, from: PgType, to: LimitedText, session: Session): Any {
        val text = if (from === Text || from is LimitedText) value as String else textOf(value, from, session)
        // parse applies the explicit-cast rule (cut to the limit, pad for char)
        return to.parse(text, session)
    }

    private fun outOfRange(typeName: String): Nothing = throw PgException.outOfRange(typeName)

    private fun toInteger(value: Any, from: PgType, min: Long, max: Long, name: String): Long {
        val v: Long = when (from) {
            Int2 -> (value as Short).toLong()
            Int4 -> (value as Int).toLong()
            Int8 -> value as Long
            Float4, Float8 -> {
                val d = if (from === Float4) (value as Float).toDouble() else value as Double
                if (d.isNaN() || d.isInfinite()) outOfRange(name)
                val r = Math.rint(d)
                if (r < min.toDouble() || r >= max.toDouble() + 1.0 && max == Long.MAX_VALUE || r > max.toDouble() && max != Long.MAX_VALUE) outOfRange(name)
                r.toLong()
            }
            is NumericType -> {
                when (val n = value as PgNumeric) {
                    is PgNumeric.Finite -> {
                        val r = n.value.setScale(0, RoundingMode.HALF_UP)
                        if (r < BigDecimal(min) || r > BigDecimal(max)) outOfRange(name)
                        r.toLong()
                    }
                    PgNumeric.NaN -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot convert NaN to $name")
                    else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot convert infinity to $name")
                }
            }
            else -> noCast(from, if (name == "smallint") Int2 else if (name == "integer") Int4 else Int8)
        }
        if (v < min || v > max) outOfRange(name)
        return v
    }

    private fun toDouble(value: Any, from: PgType): Double = when (from) {
        Int2 -> (value as Short).toDouble()
        Int4 -> (value as Int).toDouble()
        Int8 -> (value as Long).toDouble()
        Float4 -> (value as Float).toDouble()
        is NumericType -> when (val n = value as PgNumeric) {
            is PgNumeric.Finite -> n.value.toString().toDouble().also { if (it.isInfinite()) outOfRange("double precision") }
            PgNumeric.NaN -> Double.NaN
            PgNumeric.PositiveInfinity -> Double.POSITIVE_INFINITY
            PgNumeric.NegativeInfinity -> Double.NEGATIVE_INFINITY
        }
        else -> noCast(from, Float8)
    }

    private fun toFloat(value: Any, from: PgType): Float = when (from) {
        Int2 -> (value as Short).toFloat()
        Int4 -> (value as Int).toFloat()
        Int8 -> (value as Long).toFloat()
        Float8 -> {
            val d = value as Double; val f = d.toFloat()
            if (f.isInfinite() && !d.isInfinite()) outOfRange("real")
            if (f == 0.0f && d != 0.0) outOfRange("real")       // underflow
            f
        }
        is NumericType -> when (val n = value as PgNumeric) {
            is PgNumeric.Finite -> n.value.toString().toFloat().also { if (it.isInfinite()) outOfRange("real") }
            PgNumeric.NaN -> Float.NaN
            PgNumeric.PositiveInfinity -> Float.POSITIVE_INFINITY
            PgNumeric.NegativeInfinity -> Float.NEGATIVE_INFINITY
        }
        else -> noCast(from, Float4)
    }

    private fun numericTarget(value: Any, from: PgType, to: NumericType): Any {
        val n: PgNumeric = when (from) {
            Int2 -> PgNumeric.Finite(BigDecimal((value as Short).toInt()))
            Int4 -> PgNumeric.Finite(BigDecimal(value as Int))
            Int8 -> PgNumeric.Finite(BigDecimal(value as Long))
            Float8 -> fromFloat(value as Double, 15)
            Float4 -> fromFloat((value as Float).toDouble(), 6)
            is NumericType -> value as PgNumeric
            Text -> return to.parse(value as String)
            else -> noCast(from, to)
        }
        return to.coerce(n)
    }

    /** float to numeric goes through `%.{15|6}g`: that many significant digits, trailing zeros dropped. */
    private fun fromFloat(d: Double, digits: Int): PgNumeric {
        if (d.isNaN()) return PgNumeric.NaN
        if (d.isInfinite()) return if (d > 0) PgNumeric.PositiveInfinity else PgNumeric.NegativeInfinity
        if (d == 0.0) return PgNumeric.Finite(BigDecimal.ZERO)
        var r = BigDecimal(d).round(MathContext(digits, RoundingMode.HALF_EVEN)).stripTrailingZeros()
        if (r.scale() < 0) r = r.setScale(0)
        return PgNumeric.Finite(r)
    }
}

/** Casts among date, time, timestamp, timestamptz and interval (session time zone applies wherever timestamptz meets a local value). */
internal object TemporalCasts {
    private const val DAY = Temporal.USECS_PER_DAY
    // timestamp range in microseconds since 2000-01-01
    private const val TS_MIN = -211_813_488_000_000_000L
    private const val TS_MAX_EXCLUSIVE = 9_223_371_331_200_000_000L

    private fun tsRange(v: Long, what: String): Long {
        if (v < TS_MIN || v >= TS_MAX_EXCLUSIVE) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, what)
        return v
    }

    fun cast(value: Any, from: PgType, to: PgType, session: Session): Any? = when {
        from === Date && to === Timestamp -> dateToTs(value as PgDate)
        from === Date && to === Timestamptz -> {
            val d = value as PgDate
            if (d == PgDate.INFINITY || d == PgDate.NEG_INFINITY) dateToTs(d)
            else PgTimestamp(Timestamptz.toUtc(dayStart(d), session.timeZone, "date"))
        }
        from === Timestamp && to === Date -> tsToDate((value as PgTimestamp), (value as PgTimestamp).micros)
        from === Timestamptz && to === Date -> { val t = value as PgTimestamp; tsToDate(t, if (isInf(t)) 0 else Timestamptz.toLocal(t.micros, session.timeZone)) }
        from === Timestamp && to === Timestamptz -> { val t = value as PgTimestamp; if (isInf(t)) t else PgTimestamp(Timestamptz.toUtc(t.micros, session.timeZone, "timestamp")) }
        from === Timestamptz && to === Timestamp -> { val t = value as PgTimestamp; if (isInf(t)) t else PgTimestamp(Timestamptz.toLocal(t.micros, session.timeZone)) }
        from === Timestamp && to === Time -> timeOf(value as PgTimestamp, (value as PgTimestamp).micros)
        from === Timestamptz && to === Time -> { val t = value as PgTimestamp; timeOf(t, if (isInf(t)) 0 else Timestamptz.toLocal(t.micros, session.timeZone)) }
        from === Time && to === Interval -> PgInterval(0, 0, (value as PgTime).micros)
        from === Interval && to === Time -> PgTime(Math.floorMod((value as PgInterval).micros, DAY))
        else -> throw PgException(SqlState.CANNOT_COERCE, "cannot cast type ${from.name} to ${to.name}")
    }

    /** Midnight of [d] in timestamp microseconds; days far beyond the timestamp range overflow a Long, which is the same error. */
    private fun dayStart(d: PgDate): Long = try { tsRange(Math.multiplyExact(d.days.toLong(), DAY), "date out of range for timestamp") } catch (e: ArithmeticException) { throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "date out of range for timestamp") }

    private fun isInf(t: PgTimestamp) = t == PgTimestamp.INFINITY || t == PgTimestamp.NEG_INFINITY

    private fun dateToTs(d: PgDate): PgTimestamp = when (d) {
        PgDate.INFINITY -> PgTimestamp.INFINITY
        PgDate.NEG_INFINITY -> PgTimestamp.NEG_INFINITY
        else -> PgTimestamp(dayStart(d))
    }

    private fun tsToDate(t: PgTimestamp, localMicros: Long): PgDate = when (t) {
        PgTimestamp.INFINITY -> PgDate.INFINITY
        PgTimestamp.NEG_INFINITY -> PgDate.NEG_INFINITY
        else -> PgDate(Math.floorDiv(localMicros, DAY).toInt())
    }

    private fun timeOf(t: PgTimestamp, localMicros: Long): PgTime? {
        if (isInf(t)) return null
        return PgTime(Math.floorMod(localMicros, DAY))
    }
}
