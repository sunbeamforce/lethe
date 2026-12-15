// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.sql.TypeRef
import java.math.BigDecimal
import java.util.UUID

/** The type of a literal or parameter whose type is not yet known (`'abc'`, `$1`); it is resolved from context or defaults to text. */
internal object UnknownType : PgType(705, "unknown", -2) {
    override fun parse(input: String, session: Session): Any = input
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}

/** Type relationships the analyzer needs: families, implicit casts, promotion, comparison and type names. */
internal object TypeSupport {
    public fun isInteger(t: PgType) = t === Int2 || t === Int4 || t === Int8
    public fun isNumeric(t: PgType) = isInteger(t) || t is NumericType
    public fun isFloat(t: PgType) = t === Float4 || t === Float8
    public fun isNumberLike(t: PgType) = isNumeric(t) || isFloat(t)
    public fun isTextLike(t: PgType) = t === Text || t === Name || t is VarcharType || t is CharType || t === Citext
    public fun isTemporalPoint(t: PgType) = t === Date || t === Timestamp || t === Timestamptz

    /** Rank in the numeric promotion order (int2 < int4 < int8 < numeric < float4 < float8). */
    private fun rank(t: PgType) = when { t === Int2 -> 1; t === Int4 -> 2; t === Int8 -> 3; t is NumericType -> 4; t === Float4 -> 5; else -> 6 }

    /** The type both operands are converted to for arithmetic and comparison, or null if they do not mix. */
    public fun commonType(a: PgType, b: PgType): PgType? = when {
        a === UnknownType -> if (b === UnknownType) Text else b
        b === UnknownType -> a
        isNumberLike(a) && isNumberLike(b) -> when {
            isFloat(a) || isFloat(b) -> if (a === Float4 && b === Float4) Float4 else if ((a === Float4 && isInteger(b) && false)) Float4 else Float8
            a is NumericType || b is NumericType -> NumericType.UNCONSTRAINED
            else -> if (rank(a) >= rank(b)) a else b
        }
        a === Citext && b === Citext -> Citext
        a is VectorType && a === b -> a
        isTextLike(a) && isTextLike(b) -> Text
        a is RegObjType && (b === Text || b === Name) -> Text
        b is RegObjType && (a === Text || a === Name) -> Text
        a is RegObjType && (b === a || b === Oid || isInteger(b)) -> a
        b is RegObjType && (a === Oid || isInteger(a)) -> b
        (a === Oid || a === RegClass) && (b === Oid || b === RegClass || isInteger(b)) -> Oid
        (b === Oid || b === RegClass) && isInteger(a) -> Oid
        (a === Time && b === TimeTz) || (a === TimeTz && b === Time) -> TimeTz
        (a is BitType || a is VarbitType) && (b is BitType || b is VarbitType) -> if (a is BitType && b is BitType) BitTypes.Bit else BitTypes.Varbit
        (a === Cidr && b === Inet) || (a === Inet && b === Cidr) -> Inet
        a is ArrayType && b is ArrayType -> commonType(a.element, b.element)?.let { ArrayType(it) }
        a === b -> a
        isTemporalPoint(a) && isTemporalPoint(b) -> if (a === Timestamptz || b === Timestamptz) Timestamptz else Timestamp
        a is RangeType || b is RangeType || a is MultiRangeType || b is MultiRangeType -> if (a === b) a else null
        a::class == b::class -> a
        else -> null
    }

    /** Postgres's implicit cast rules (the ones that apply without writing `::`). */
    public fun implicitlyCastable(from: PgType, to: PgType): Boolean = when {
        from === to || from === UnknownType -> true
        from is VectorType && to is ArrayType && to !is VectorType && from.element === to.element -> true          // int2vector and oidvector are arrays of their element type
        isNumberLike(from) && isNumberLike(to) -> if (isFloat(from) && !isFloat(to)) false else if (to is NumericType) !isFloat(from) else rank(from) <= rank(to) || (to is NumericType)
        isTextLike(from) && isTextLike(to) -> true
        from is RegObjType && (to === Text || to === Name) -> true
        (from is RegObjType && (to === Oid || to === Int8 || to === Int4)) || (to is RegObjType && (from === Oid || from === Int4 || from === Int8)) -> true
        (from === Oid || from === RegClass || isInteger(from)) && (to === Oid || to === RegClass) -> true
        from === Oid && isInteger(to) && to !== Int2 -> true
        isTemporalPoint(from) && isTemporalPoint(to) -> (from === Date && to !== Date) || (from === Timestamp && to === Timestamptz)
        from === Cidr && to === Inet -> true
        from === Time && to === TimeTz -> true
        from is BitType && to is VarbitType -> true
        from is BitType && to is BitType || from is VarbitType && to is VarbitType -> true
        from is ArrayType && to is ArrayType -> implicitlyCastable(from.element, to.element)
        from::class == to::class -> true
        from === Time && to === Interval -> true
        else -> false
    }

    /** Assignment casts (INSERT/UPDATE into a column): the implicit ones plus numeric rounding to integers and anything to text. */
    public fun assignable(from: PgType, to: PgType): Boolean = implicitlyCastable(from, to) || (isNumberLike(from) && isNumberLike(to)) || isTextLike(to) ||
        (isTemporalPoint(from) && (isTemporalPoint(to) || to === Time)) || (from === Interval && to === Time)

    /** Type name as `format_type` prints it (used in error messages and, later, the catalog). */
    /** The server's limits on a character or bit length written in a type: at least 1, at most [max] (22023). */
    private fun checkLength(type: String, n: Int, max: Int) {
        if (n < 1) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "length for type $type must be at least 1")
        if (n > max) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "length for type $type cannot exceed $max")
    }

    public fun display(t: PgType): String = when (t) { is VectorType -> t.name; is ArrayType -> display(t.element) + "[]"; is VarbitType -> "bit varying"; is VarcharType -> "character varying"; is CharType -> "character"; is NumericType -> "numeric"; else -> t.name }

    /** Resolves a type as written in SQL (`varchar(20)`, `int4`, `timestamptz`, `bigserial`) to an engine type. Serial pseudo-types resolve to their integer type. */
    /** Finds a type the database defines (enums) by its name as written, with or without schema; set by the session around each statement. */
    public val userTypes = ThreadLocal<((String) -> PgType?)?>()

    public fun resolve(r: TypeRef): PgType {
        if (r.isArray) return ArrayType(resolve(r.copy(isArray = false)))
        val m = r.mods
        return when (r.name) {
            "int2vector" -> VectorType.Int2Vector
            "oidvector" -> VectorType.OidVector
            "int2", "smallint", "smallserial", "serial2" -> Int2
            "int4", "int", "integer", "serial", "serial4" -> Int4
            "int8", "bigint", "bigserial", "serial8" -> Int8
            "float4", "real" -> Float4
            "float8", "double precision" -> Float8
            "numeric", "decimal" -> if (m.isEmpty()) NumericType.UNCONSTRAINED else NumericType(m[0].also { if (it !in 1..1000) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "NUMERIC precision $it must be between 1 and 1000") }, m.getOrElse(1) { 0 })
            "bool", "boolean" -> Bool
            "text" -> Text
            "name" -> Name
            "regproc" -> RegObjType.RegProc
            "regprocedure" -> RegObjType.RegProcedure
            "regoper" -> RegObjType.RegOper
            "regoperator" -> RegObjType.RegOperator
            "regtype" -> RegObjType.RegType
            "regnamespace" -> RegObjType.RegNamespace
            "regrole" -> RegObjType.RegRole
            "regcollation" -> RegObjType.RegCollation
            "regdictionary" -> RegObjType.RegDictionary
            "record" -> RecordType(emptyList())
            "jsonb" -> Jsonb
            "jsonpath" -> JsonPathType
            "refcursor" -> Refcursor
            "tsvector" -> TsVectorType
            "tsquery" -> TsQueryType
            "regconfig" -> RegConfig
            "json" -> JsonType
            "varchar", "character varying" -> VarcharType(m.firstOrNull()?.also { checkLength("varchar", it, 10485760) })
            "bpchar", "char", "character" -> if (r.name == "bpchar" && m.isEmpty()) CharType(null) else CharType((m.firstOrNull() ?: 1).also { if (m.isNotEmpty()) checkLength("char", it, 10485760) })
            "bytea" -> Bytea
            "uuid" -> Uuid
            "timetz" -> TimeTz
            "money" -> Money
            "pg_lsn" -> PgLsn
            "aclitem" -> AclItem
            "anyelement", "anyarray", "anynonarray", "anycompatible", "anycompatiblearray", "anycompatiblenonarray" -> PseudoTypes.byName(r.name)!!
            "xml" -> Xml
            "point" -> GPoint
            "lseg" -> GLseg
            "box" -> GBox
            "line" -> GLine
            "circle" -> GCircle
            "path" -> GPath
            "polygon" -> GPolygon
            "xid" -> Xid
            "tid" -> Tid
            "xid8" -> Xid8
            "pg_snapshot" -> PgSnapshotType
            "txid_snapshot" -> TxidSnapshotType
            "bit" -> BitType((m.firstOrNull() ?: 1).also { checkLength("bit", it, 83886080) }); "varbit", "bit varying" -> VarbitType(m.firstOrNull()?.also { checkLength("varbit", it, 83886080) })
            "int4range", "int8range", "numrange", "tsrange", "tstzrange", "daterange" -> RangeTypes.byName(r.name)!!
            "int4multirange", "int8multirange", "nummultirange", "tsmultirange", "tstzmultirange", "datemultirange" -> RangeTypes.multirangeByName(r.name)!!
            "inet" -> Inet; "cidr" -> Cidr; "macaddr" -> MacAddr; "macaddr8" -> MacAddr8
            "regclass" -> RegClass
            "oid" -> Oid
            "date" -> Date
            "time" -> Time
            "timestamp" -> Timestamp
            "timestamptz" -> Timestamptz
            "interval" -> Interval
            "void" -> Void
            else -> userTypes.get()?.invoke(r.name) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${r.name}\" does not exist")
        }
    }

    /** The type values of [t] have: a domain is its base type (also as the element of an array). */
    public fun unwrap(t: PgType): PgType = when {
        t is DomainType -> t.base
        t is ArrayType && t.element is DomainType -> ArrayType(unwrap(t.element))
        else -> t
    }

    public fun isSerial(r: TypeRef) = r.name in setOf("smallserial", "serial2", "serial", "serial4", "bigserial", "serial8")

    /** [compare] for two values that may be text, ordered by [collation] (null: the database default). */
    public fun compare(a: Any, b: Any, collation: String?): Int = if (a is String && b is String) TextCollation.compare(a, b, collation) else compare(a, b)

    /** Total order used by ORDER BY, comparison operators and indexes (the default collation for text, NaN greatest for floats and numerics). */
    @Suppress("UNCHECKED_CAST")
    public fun compare(a: Any, b: Any): Int = when (a) {
        is Short -> if (b is Number) compareNumber(a, b) else error("compare $a $b")
        is Int, is Long -> compareNumber(a as Number, b as Number)
        is Float, is Double -> compareNumber(a as Number, b as Number)
        is PgNumeric -> compareNumeric(a, b as PgNumeric)
        is String -> TextCollation.compare(a, b as String)
        is JsonbValue -> a.compareTo(b as JsonbValue)
        is TsVectorValue -> compareCodePoints(a.toString(), b.toString())
        is TsQueryValue -> compareCodePoints(a.toString(), b.toString())
        is PgBits -> a.compareTo(b as PgBits)
        is PgTimeTz -> a.compareTo(b as PgTimeTz)
        is PgPoint, is PgLine, is PgLseg, is PgBox, is PgPath, is PgPolygon, is PgCircle -> throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an ordering operator for type ${ if (a is PgPoint) "point" else if (a is PgLine) "line" else if (a is PgLseg) "lseg" else if (a is PgBox) "box" else if (a is PgPath) "path" else if (a is PgPolygon) "polygon" else "circle" }")
        is PgXml -> throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an ordering operator for type xml")
        is JsonPathValue -> throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an ordering operator for type jsonpath")
        is PgU64 -> a.compareTo(b as PgU64)
        is PgTid -> a.compareTo(b as PgTid)
        is PgReg -> a.compareTo(b as PgReg)
        is PgSnapshot -> compareCodePoints(a.toString(), b.toString())
        is PgCitext -> a.compareTo(b as PgCitext)
        is PgHstore -> a.compareTo(b as PgHstore)
        is PgLtree -> a.compareTo(b as PgLtree)
        is PgRange -> a.compareTo(b as PgRange)
        is PgMultiRange -> a.compareTo(b as PgMultiRange)
        is PgInet -> a.compareTo(b as PgInet)
        is PgMac -> a.compareTo(b as PgMac)
        is Boolean -> a.compareTo(b as Boolean)
        is EnumValue -> a.compareTo(b as EnumValue)
        is UUID -> compareUnsigned(a, b as UUID)
        is ByteArray -> java.util.Arrays.compareUnsigned(a, b as ByteArray)
        is PgDate -> a.days.compareTo((b as PgDate).days)
        is PgTime -> a.micros.compareTo((b as PgTime).micros)
        is PgTimestamp -> a.micros.compareTo((b as PgTimestamp).micros)
        is PgInterval -> intervalKey(a).compareTo(intervalKey(b as PgInterval))
        is List<*> -> ArrayValues.compare(a, b as List<*>) { p, q -> compare(p, q) }
        else -> error("cannot compare ${a::class}")
    }

    private fun intervalKey(i: PgInterval): java.math.BigInteger =
        java.math.BigInteger.valueOf(i.months.toLong() * 30 * 86_400_000_000L).add(java.math.BigInteger.valueOf(i.days.toLong() * 86_400_000_000L)).add(java.math.BigInteger.valueOf(i.micros))

    private fun compareUnsigned(a: UUID, b: UUID): Int { val c = java.lang.Long.compareUnsigned(a.mostSignificantBits, b.mostSignificantBits); return if (c != 0) c else java.lang.Long.compareUnsigned(a.leastSignificantBits, b.leastSignificantBits) }

    private fun compareNumber(a: Number, b: Number): Int = when {
        a is Double || b is Double || a is Float || b is Float -> {
            val x = a.toDouble(); val y = b.toDouble()
            if (x.isNaN()) (if (y.isNaN()) 0 else 1) else if (y.isNaN()) -1 else x.compareTo(y).let { if (x == y) 0 else it }
        }
        else -> a.toLong().compareTo(b.toLong())
    }

    private fun compareNumeric(a: PgNumeric, b: PgNumeric): Int {
        fun rank(n: PgNumeric) = when (n) { PgNumeric.NegativeInfinity -> 0; is PgNumeric.Finite -> 1; PgNumeric.PositiveInfinity -> 2; PgNumeric.NaN -> 3 }
        val ra = rank(a); val rb = rank(b)
        return if (ra != 1 || rb != 1) ra.compareTo(rb) else (a as PgNumeric.Finite).value.compareTo((b as PgNumeric.Finite).value)
    }

    /** Compares by code point, which equals UTF-8 byte order (the `C` collation, ADR 0008); String.compareTo would order surrogate pairs wrongly. */
    public fun compareCodePoints(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val x = a.codePointAt(i); val y = b.codePointAt(j)
            if (x != y) return x.compareTo(y)
            i += Character.charCount(x); j += Character.charCount(y)
        }
        return (a.length - i).compareTo(b.length - j)
    }

    /** A hashable, equality-by-SQL-value key for index lookups (1.0 equals 1.00, byte arrays by content). */
    public fun key(v: Any?): Any? = when (v) {
        is ByteArray -> v.toList()
        is PgNumeric.Finite -> PgNumeric.Finite(if (v.value.signum() == 0) BigDecimal.ZERO else v.value.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it })
        is Float -> if (v == -0.0f) 0.0f else v
        is Double -> if (v == -0.0) 0.0 else v
        is Short -> v.toLong(); is Int -> v.toLong()
        is PgInterval -> intervalKey(v)
        is PgArray -> listOf(v.dims.toList(), v.lowers.toList(), v.map { key(it) })
        is List<*> -> v.map { key(it) }
        else -> v
    }
}
