// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.nio.ByteBuffer

/** A value of `regtype`, `regnamespace`, `regrole`, `regproc`, `regprocedure`, `regoper` or `regoperator`: the object's oid and its printed name. Equality and order follow the oid. */
internal class PgReg(val oid: Long, val text: String) : Comparable<PgReg> {
    override fun compareTo(other: PgReg) = oid.compareTo(other.oid)
    override fun equals(other: Any?) = other is PgReg && oid == other.oid
    override fun hashCode() = oid.hashCode()
    override fun toString() = text
}

/** The object lookups the running session provides to the `reg*` input functions (set around each statement). */
internal object RegObjects {
    public val resolver = ThreadLocal<((String, String) -> PgReg)?>()
    public val namer = ThreadLocal<((String, Long) -> String?)?>()
}

/** One of the `reg*` types other than `regclass`; [kind] is its name. */
internal class RegObjType(oid: Int, val kind: String) : PgType(oid, kind, 4) {
    override fun parse(input: String, session: Session): Any {
        val s = input.trim()
        if (s.isNotEmpty() && s.all { it.isDigit() }) {
            val n = s.toLong()
            if (n > 4294967295L) throw PgException.outOfRangeInput(kind, input)
            return PgReg(n, if (n == 0L) "-" else RegObjects.namer.get()?.invoke(kind, n) ?: s)
        }
        val r = RegObjects.resolver.get() ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$kind lookup outside a statement")
        return r(kind, s)
    }
    override fun format(value: Any, session: Session) = (value as PgReg).text
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(4).putInt((value as PgReg).oid.toInt()).array()
    override fun decode(bytes: ByteArray): Any = parse((ByteBuffer.wrap(bytes).int.toLong() and 0xFFFFFFFFL).toString(), Session())

    public companion object {
        public val RegType = RegObjType(2206, "regtype")
        public val RegNamespace = RegObjType(4089, "regnamespace")
        public val RegRole = RegObjType(4096, "regrole")
        public val RegProc = RegObjType(24, "regproc")
        public val RegProcedure = RegObjType(2202, "regprocedure")
        public val RegOper = RegObjType(2203, "regoper")
        public val RegOperator = RegObjType(2204, "regoperator")
        public val RegCollation = RegObjType(4191, "regcollation")
        public val RegDictionary = RegObjType(3769, "regdictionary")
        public val all = listOf(RegType, RegNamespace, RegRole, RegProc, RegProcedure, RegOper, RegOperator, RegCollation, RegDictionary)
    }
}
