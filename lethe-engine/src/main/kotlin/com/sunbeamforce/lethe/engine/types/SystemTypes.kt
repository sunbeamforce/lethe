// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.engine.PostgresVersion
import java.math.BigInteger
import java.nio.ByteBuffer

/** An unsigned 64-bit number (`pg_lsn`, `xid8`), ordered as unsigned. */
internal class PgU64(val v: Long) : Comparable<PgU64> {
    override fun compareTo(other: PgU64) = java.lang.Long.compareUnsigned(v, other.v)
    override fun equals(other: Any?) = other is PgU64 && v == other.v
    override fun hashCode() = v.hashCode()
    override fun toString(): String = java.lang.Long.toUnsignedString(v)
    public fun big(): BigInteger = BigInteger(toString())
}

/** `pg_lsn`: a write-ahead-log position, printed as two hex halves (`16/B374D848`). */
internal object PgLsn : PgType(3220, "pg_lsn", 8) {
    private val form = Regex("^([0-9A-Fa-f]{1,8})/([0-9A-Fa-f]{1,8})$")
    override fun parse(input: String, session: Session): Any {
        val m = form.matchEntire(input.trim()) ?: throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type pg_lsn: \"$input\"")
        return PgU64((m.groupValues[1].toLong(16) shl 32) or m.groupValues[2].toLong(16))
    }
    override fun format(value: Any, session: Session): String {
        val v = (value as PgU64).v
        val low = java.lang.Long.toHexString(v and 0xFFFFFFFFL).uppercase()
        return java.lang.Long.toHexString(v ushr 32).uppercase() + "/" + (if (PostgresVersion.default.major >= 19) low.padStart(8, '0') else low)          // 19 pads the second half to eight digits
    }
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong((value as PgU64).v).array()
    override fun decode(bytes: ByteArray): Any = PgU64(ByteBuffer.wrap(bytes).long)
}

/** `xid8`: a 64-bit transaction id. */
internal object Xid8 : PgType(5069, "xid8", 8) {
    override fun parse(input: String, session: Session): Any {
        val s = input.trim()
        if (s.isEmpty() || !s.all { it.isDigit() }) throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type xid8: \"$input\"")
        val b = BigInteger(s)
        if (b.bitLength() > 64) throw PgException.outOfRangeInput("xid8", input)
        return PgU64(b.toLong())
    }
    override fun format(value: Any, session: Session) = value.toString()
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong((value as PgU64).v).array()
    override fun decode(bytes: ByteArray): Any = PgU64(ByteBuffer.wrap(bytes).long)
}

/** `xid`: a 32-bit transaction id; only equality applies. The value is a Long. */
internal object Xid : PgType(28, "xid", 4) {
    override fun parse(input: String, session: Session): Any {
        val v = IntegerText.parse(input.trim(), Long.MIN_VALUE, Long.MAX_VALUE, "xid")
        if (v < Int.MIN_VALUE || v > 4294967295L) throw PgException.outOfRangeInput("xid", input)
        return if (v < 0) v + 4294967296L else v
    }
    override fun format(value: Any, session: Session) = (value as Long).toString()
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(4).putInt((value as Long).toInt()).array()
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).int.toLong() and 0xFFFFFFFFL
}

/** A transaction snapshot: transactions below [xmin] are visible, from [xmax] on are not, and those in [xip] are still running. */
internal data class PgSnapshot(val xmin: Long, val xmax: Long, val xip: List<Long>) {
    public fun visible(x: PgU64): Boolean = x.compareTo(PgU64(xmin)) < 0 || (x.compareTo(PgU64(xmax)) < 0 && x.v !in xip)
    override fun toString() = "$xmin:$xmax:" + xip.joinToString(",")
}

/** `pg_snapshot` and its older name `txid_snapshot`. */
internal open class SnapshotType(oid: Int, name: String) : PgType(oid, name, -1) {
    private fun bad(input: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type $name: \"$input\"")
    override fun parse(input: String, session: Session): Any {
        val parts = input.trim().split(':')
        if (parts.size != 3) throw bad(input)
        fun num(s: String): Long { if (s.isEmpty() || !s.all { it.isDigit() }) throw bad(input); return try { java.lang.Long.parseUnsignedLong(s) } catch (e: NumberFormatException) { throw bad(input) } }
        val xmin = num(parts[0]); val xmax = num(parts[1])
        if (xmin == 0L || xmax == 0L || java.lang.Long.compareUnsigned(xmin, xmax) > 0) throw bad(input)
        val xip = if (parts[2].isEmpty()) emptyList() else parts[2].split(',').map { num(it) }
        var prev = -1L
        for (x in xip) {
            if (java.lang.Long.compareUnsigned(x, xmin) < 0 || java.lang.Long.compareUnsigned(x, xmax) >= 0) throw bad(input)
            if (prev != -1L && java.lang.Long.compareUnsigned(x, prev) < 0) throw bad(input)
            prev = x
        }
        return PgSnapshot(xmin, xmax, xip.distinct())
    }
    override fun format(value: Any, session: Session) = (value as PgSnapshot).let { s -> java.lang.Long.toUnsignedString(s.xmin) + ":" + java.lang.Long.toUnsignedString(s.xmax) + ":" + s.xip.joinToString(",") { java.lang.Long.toUnsignedString(it) } }
    override fun encode(value: Any): ByteArray = (value as PgSnapshot).let { s -> ByteBuffer.allocate(20 + 8 * s.xip.size).putInt(s.xip.size).putLong(s.xmin).putLong(s.xmax).also { b -> s.xip.forEach { b.putLong(it) } }.array() }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { b -> val n = b.int; val lo = b.long; val hi = b.long; PgSnapshot(lo, hi, List(n) { b.long }) }
}

internal object PgSnapshotType : SnapshotType(5038, "pg_snapshot")
internal object TxidSnapshotType : SnapshotType(2970, "txid_snapshot")

/** A tuple identifier: the heap page and the item on it (`ctid`), ordered by page then item. */
internal data class PgTid(val page: Long, val item: Int) : Comparable<PgTid> {
    override fun compareTo(other: PgTid) = compareValuesBy(this, other, { it.page }, { it.item })
}

/** `tid`: printed as `(page,item)`. */
internal object Tid : PgType(27, "tid", 6) {
    private fun bad(input: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type tid: \"$input\"")
    override fun parse(input: String, session: Session): Any {
        val m = Regex("\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*").matchEntire(input) ?: throw bad(input)
        return PgTid(m.groupValues[1].toLong(), m.groupValues[2].toInt())
    }
    override fun format(value: Any, session: Session) = (value as PgTid).let { "(${it.page},${it.item})" }
    override fun encode(value: Any): ByteArray = (value as PgTid).let { ByteBuffer.allocate(6).putInt(it.page.toInt()).putShort(it.item.toShort()).array() }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { b -> PgTid(b.int.toLong() and 0xFFFFFFFFL, b.short.toInt() and 0xFFFF) }
}
