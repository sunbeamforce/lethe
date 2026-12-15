// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/**
 * A Postgres 16 type as seen by clients: oid, name, fixed length (-1 for variable) and the codecs. Values are plain
 * Kotlin objects: Short, Int, Long, Boolean, String, ByteArray, java.util.UUID, ... (null is SQL NULL, handled by callers).
 */
internal sealed class PgType(val oid: Int, val name: String, val typlen: Int) {
    /** Parses Postgres text input (the type's `*_in` function). Throws [PgException] with the SQLSTATE Postgres would raise. */
    public abstract fun parse(input: String, session: Session = Session.DEFAULT): Any

    /** Formats a value as Postgres text output (the type's `*_out` function). */
    public abstract fun format(value: Any, session: Session = Session.DEFAULT): String

    /** Encodes a value in Postgres's binary wire format (the type's `*_send` function). */
    public abstract fun encode(value: Any): ByteArray

    /** Decodes Postgres's binary wire format (the type's `*_recv` function). */
    public abstract fun decode(bytes: ByteArray): Any

    override fun toString() = name
}

/** Session settings that change type input and output. */
internal data class Session(val timeZone: java.time.ZoneId = java.time.ZoneOffset.UTC) {
internal companion object { val DEFAULT = Session() }
}

internal object PgTypes {
    public val all: List<PgType> get() = listOf(AclItem, Bool, Bytea, Int8, Int2, Int4, Text, Uuid, Float4, Float8, NumericType.UNCONSTRAINED, Date, Time, Timestamp, Timestamptz, Interval, Oid, RegClass, Name, Refcursor, TsVectorType, TsQueryType, RegConfig, Jsonb, JsonType, JsonPathType, Void, Inet, Cidr, MacAddr, MacAddr8, Citext, Hstore, VectorType.Int2Vector, VectorType.OidVector, LtreeType, LqueryType, LtxtqueryType) + RangeTypes.all + RangeTypes.multiranges + listOf(BitTypes.Bit, BitTypes.Varbit, TimeTz, Money, PgLsn, Xid, Xid8, PgSnapshotType, TxidSnapshotType) + RegObjType.all + GeoTypes.all + Xml
    /** The type for a wire OID; the length-limited text types come back unconstrained (their typmod arrives separately). */
    public fun byOid(oid: Int): PgType? = all.firstOrNull { it.oid == oid } ?: when (oid) { 1043 -> VarcharType(); 1042 -> CharType(null); else -> ArrayType.byOid(oid) }
}
