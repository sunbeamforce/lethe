// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** `anyelement`, `anyarray`, `anynonarray` and the `anycompatible` family: types a function declares so that the real types come from its arguments. They never hold a value. */
internal class PseudoType(oid: Int, name: String, val isArray: Boolean, val compatible: Boolean) : PgType(oid, name, 4) {
    override fun parse(input: String, session: Session): Any = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot accept a value of type $name")
    override fun format(value: Any, session: Session): String = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot display a value of type $name")
    override fun encode(value: Any): ByteArray = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot display a value of type $name")
    override fun decode(bytes: ByteArray): Any = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot accept a value of type $name")
}

internal object PseudoTypes {
    public val AnyElement = PseudoType(2283, "anyelement", isArray = false, compatible = false)
    public val AnyArray = PseudoType(2277, "anyarray", isArray = true, compatible = false)
    public val AnyNonArray = PseudoType(2776, "anynonarray", isArray = false, compatible = false)
    public val AnyCompatible = PseudoType(5077, "anycompatible", isArray = false, compatible = true)
    public val AnyCompatibleArray = PseudoType(5078, "anycompatiblearray", isArray = true, compatible = true)
    public val AnyCompatibleNonArray = PseudoType(5079, "anycompatiblenonarray", isArray = false, compatible = true)
    public val all = listOf(AnyElement, AnyArray, AnyNonArray, AnyCompatible, AnyCompatibleArray, AnyCompatibleNonArray)
    public fun byName(n: String): PseudoType? = all.firstOrNull { it.name == n }
}
