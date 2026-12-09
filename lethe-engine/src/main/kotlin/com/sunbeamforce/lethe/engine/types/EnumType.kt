// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** A value of an enum type: ordered by the position its label has in the type ([order]), equal when type and label are. */
internal data class EnumValue(val type: String, val label: String, val order: Double) : Comparable<EnumValue> {
    override fun compareTo(other: EnumValue): Int = order.compareTo(other.order)
}

/**
 * `CREATE TYPE name AS ENUM ('a', 'b', ...)`: text in and out, binary as the label (as Postgres's `enum_send`), ordering by declaration position. New labels can be
 * added later, before or after an existing one; labels are never removed or renamed.
 */
internal class EnumType(oid: Int, val arrayOid: Int, var schema: String, name: String, labels: List<String>) : PgType(oid, name, 4), com.sunbeamforce.lethe.engine.AclHolder {
    private val entries = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Double>>().also { l -> labels.forEachIndexed { i, s -> l += s to (i + 1).toDouble() } }
    /** The transaction (top-level id) that created the type while it is not known to have committed; 0 afterwards. */
    public @Volatile var createdBy = 0L
    @Volatile override var owner: String = ""
    @Volatile override var acl: List<com.sunbeamforce.lethe.engine.AclEntry>? = null
    public val qualified: String get() = "$schema.$name"

    public val labels: List<String> get() = entries.sortedBy { it.second }.map { it.first }

    public fun has(label: String) = entries.any { it.first == label }

    /** Gives the label [from] the name [to], keeping its place in the sort order. */
    public fun rename(from: String, to: String) { val i = entries.indexOfFirst { it.first == from }; if (i >= 0) entries[i] = to to entries[i].second }

    /** Adds [label] at the end, or just before/after [neighbor]. Returns the sort order it got (so the addition can be undone). */
    public @Synchronized fun add(label: String, neighbor: String?, after: Boolean): Double {
        val sorted = entries.sortedBy { it.second }
        val order = when {
            neighbor == null -> (sorted.lastOrNull()?.second ?: 0.0) + 1.0
            else -> {
                val i = sorted.indexOfFirst { it.first == neighbor }
                if (i < 0) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "\"$neighbor\" is not an existing enum label")
                if (after) { val a = sorted[i].second; val b = sorted.getOrNull(i + 1)?.second; if (b == null) a + 1.0 else (a + b) / 2 }
                else { val b = sorted[i].second; val a = sorted.getOrNull(i - 1)?.second; if (a == null) b - 1.0 else (a + b) / 2 }
            }
        }
        entries += label to order
        return order
    }

    public @Synchronized fun remove(label: String) { entries.removeIf { it.first == label } }

    /** Every value of the type in sort order (for `enum_range`, `enum_first`, `enum_last`). */
    public fun values(): List<EnumValue> = entries.sortedBy { it.second }.map { EnumValue(qualified, it.first, it.second) }

    private fun valueOf(label: String): EnumValue? = entries.firstOrNull { it.first == label }?.let { EnumValue(qualified, it.first, it.second) }

    override fun parse(input: String, session: Session): Any = valueOf(input) ?: throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input value for enum $name: \"$input\"")
    override fun format(value: Any, session: Session) = (value as EnumValue).label
    override fun encode(value: Any): ByteArray = (value as EnumValue).label.toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = parse(String(bytes, Charsets.UTF_8), Session.DEFAULT)
}
