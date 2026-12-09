// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal
import java.math.BigInteger

/** Operators and functions of `pg_lsn`, `xid8` and the snapshot types. */
internal object XidFunctions {
    private val MAX = BigInteger.ONE.shiftLeft(64)
    private fun lsnRange(): Nothing = throw PgException(SqlState.INVALID_PARAMETER_VALUE, "pg_lsn out of range")
    private fun fromBig(b: BigInteger): PgU64 { if (b.signum() < 0 || b >= MAX) lsnRange(); return PgU64(b.toLong()) }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        val ll = l0.type === PgLsn; val rl = r0.type === PgLsn
        if (!ll && !rl) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        fun isNum(t: PgType) = t === Int2 || t === Int4 || t === Int8 || t is NumericType || t === UnknownType
        fun num(b: Bound) = a.coerce(b, NumericType.UNCONSTRAINED)
        fun big(x: Any?): BigDecimal = (x as? PgNumeric.Finite)?.value ?: throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "cannot convert NaN to pg_lsn")
        fun toLong(d: BigDecimal): BigInteger = d.setScale(0, java.math.RoundingMode.HALF_EVEN).toBigIntegerExact()
        if (op == "-" && ll && rl) return BCall(NumericType.UNCONSTRAINED, listOf(l0, r0), true, op) { v, _ -> PgNumeric.Finite(BigDecimal((v[0] as PgU64).big() - (v[1] as PgU64).big())) }
        if (op == "+" && ll && isNum(r0.type)) return BCall(PgLsn, listOf(l0, num(r0)), true, op) { v, _ -> fromBig((v[0] as PgU64).big() + toLong(big(v[1]))) }
        if (op == "+" && rl && isNum(l0.type)) return BCall(PgLsn, listOf(num(l0), r0), true, op) { v, _ -> fromBig((v[1] as PgU64).big() + toLong(big(v[0]))) }
        if (op == "-" && ll && isNum(r0.type)) return BCall(PgLsn, listOf(l0, num(r0)), true, op) { v, _ -> fromBig((v[0] as PgU64).big() - toLong(big(v[1]))) }
        if (op in setOf("+", "-", "*", "/")) no()
        return null
    }

    private fun lsnNow(c: EvalContext): PgU64 = PgU64(0x1000000L + ((c.env as EngineSession).topXid) * 4096L)
    private fun xidOf(x: Any?): Long = if (x is PgU64) x.v else x as Long

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun arity(vararg n: Int) { if (args.size !in n) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist") }
        fun snap(i: Int, want: SnapshotType): Bound = if (args[i].type is SnapshotType) args[i] else a.coerce(args[i], want)
        return when (name) {
            "pg_current_wal_lsn", "pg_current_wal_insert_lsn", "pg_current_wal_flush_lsn" -> { arity(0); BCall(PgLsn, emptyList(), false, name) { _, c -> lsnNow(c) } }
            "pg_last_wal_replay_lsn", "pg_last_wal_receive_lsn" -> { arity(0); BCall(PgLsn, emptyList(), false, name) { _, _ -> null } }
            "pg_current_xact_id", "pg_current_xact_id_if_assigned" -> { arity(0); BCall(Xid8, emptyList(), false, name) { _, c -> PgU64((c.env as EngineSession).topXid) } }
            "pg_xact_status" -> { arity(1)
                val x = if (args[0].type === Xid8) args[0] else a.coerce(args[0], Xid8)
                BCall(Text, listOf(x), true, name) { v, c -> val s = c.env as EngineSession; if ((v[0] as PgU64).v == s.topXid) "in progress" else "committed" } }
            "pg_xact_commit_timestamp" -> { arity(1); BCall(Timestamptz, listOf(a.coerce(args[0], Xid)), true, name) { _, _ -> null } }
            "pg_current_snapshot", "txid_current_snapshot" -> { arity(0)
                val t: PgType = if (name == "pg_current_snapshot") PgSnapshotType else TxidSnapshotType
                BCall(t, emptyList(), false, name) { _, c -> val x = (c.env as EngineSession).topXid; PgSnapshot(x, x + 1, emptyList()) } }
            "pg_snapshot_xmin", "pg_snapshot_xmax" -> { arity(1); val s = snap(0, PgSnapshotType); BCall(Xid8, listOf(s), true, name) { v, _ -> (v[0] as PgSnapshot).let { PgU64(if (name.endsWith("xmin")) it.xmin else it.xmax) } } }
            "txid_snapshot_xmin", "txid_snapshot_xmax" -> { arity(1); val s = snap(0, TxidSnapshotType); BCall(Int8, listOf(s), true, name) { v, _ -> (v[0] as PgSnapshot).let { if (name.endsWith("xmin")) it.xmin else it.xmax } } }
            "pg_visible_in_snapshot" -> { arity(2); BCall(Bool, listOf(a.coerce(args[0], Xid8), snap(1, PgSnapshotType)), true, name) { v, _ -> (v[1] as PgSnapshot).visible(v[0] as PgU64) } }
            "txid_visible_in_snapshot" -> { arity(2); BCall(Bool, listOf(a.coerce(args[0], Int8), snap(1, TxidSnapshotType)), true, name) { v, _ -> (v[1] as PgSnapshot).visible(PgU64(v[0] as Long)) } }
            else -> null
        }
    }
}
