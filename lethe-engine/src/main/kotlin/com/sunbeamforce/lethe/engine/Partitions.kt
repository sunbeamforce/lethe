// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** How a partitioned table is split: RANGE, LIST or HASH over [columns] (indexes into the table's columns). */
internal class PartitionKey(val strategy: String, val columns: List<Int>)

/** Which rows a partition takes. Range ends are lists with one entry per key column: a value, or [MIN] / [MAX]. */
internal sealed class PartitionBound {
    class Range(val from: List<Any?>, val to: List<Any?>) : PartitionBound()
    class Values(val values: List<Any?>) : PartitionBound()
    class Hash(val modulus: Int, val remainder: Int) : PartitionBound()
    data object Default : PartitionBound()
    companion object { val MIN = Any(); val MAX = Any() }
}

internal class Partition(val table: Table, val bound: PartitionBound)

internal object Partitions {
    /** Compares a range end with a row's key: negative when [end] sorts before the key. NULL keys never compare (they belong to no range). */
    private fun compareEnd(end: List<Any?>, key: List<Any?>): Int {
        for (i in end.indices) {
            val e = end[i]; val k = key[i]
            if (e === PartitionBound.MIN) { return -1 }
            if (e === PartitionBound.MAX) { return 1 }
            val c = TypeSupport.compare(e!!, k!!)
            if (c != 0) return c
        }
        return 0
    }

    fun hashOf(key: List<Any?>): Int {
        var h = 17
        for (v in key) h = h * 31 + (v?.let { TypeSupport.key(it).hashCode() } ?: 0)
        return h
    }

    private fun matches(b: PartitionBound, key: List<Any?>): Boolean = when (b) {
        is PartitionBound.Range -> key.none { it == null } && compareEnd(b.from, key) <= 0 && compareEnd(b.to, key) > 0
        is PartitionBound.Values -> b.values.any { v -> (v == null && key[0] == null) || (v != null && key[0] != null && TypeSupport.compare(v, key[0]!!) == 0) }
        is PartitionBound.Hash -> Math.floorMod(hashOf(key), b.modulus) == b.remainder
        PartitionBound.Default -> false
    }

    /** The leaf table that stores a row with these values, or null when no partition takes it. */
    fun route(t: Table, vals: Array<Any?>): Table? {
        val pk = t.partitionKey ?: return t
        val key = pk.columns.map { vals[it] }
        val hit = t.partitions.firstOrNull { matches(it.bound, key) } ?: t.partitions.firstOrNull { it.bound === PartitionBound.Default } ?: return null
        return route(hit.table, vals)
    }

    /** The bound as `pg_get_expr(relpartbound, oid)` shows it: `FOR VALUES FROM (1) TO (10)`, `FOR VALUES IN ('a')`, `FOR VALUES WITH (modulus 4, remainder 1)` or `DEFAULT`. */
    fun describe(parent: Table, b: PartitionBound): String {
        val key = parent.partitionKey!!
        fun lit(i: Int, v: Any?): String = when {
            v === PartitionBound.MIN -> "MINVALUE"; v === PartitionBound.MAX -> "MAXVALUE"; v == null -> "NULL"
            else -> parent.columns[key.columns[i.coerceAtMost(key.columns.size - 1)]].type.let { t -> val text = t.format(v, Session.DEFAULT); if (TypeSupport.isNumberLike(t) || t === Bool) text else "'" + text.replace("'", "''") + "'" }
        }
        return when (b) {
            is PartitionBound.Range -> "FOR VALUES FROM (${b.from.mapIndexed { i, v -> lit(i, v) }.joinToString(", ")}) TO (${b.to.mapIndexed { i, v -> lit(i, v) }.joinToString(", ")})"
            is PartitionBound.Values -> "FOR VALUES IN (${b.values.joinToString(", ") { lit(0, it) }})"
            is PartitionBound.Hash -> "FOR VALUES WITH (modulus ${b.modulus}, remainder ${b.remainder})"
            PartitionBound.Default -> "DEFAULT"
        }
    }

    /** Does a row belong in this partition under the bounds of every ancestor (the partition constraint)? */
    fun satisfied(leaf: Table, vals: Array<Any?>): Boolean {
        var root = leaf
        while (root.partitionParent != null) root = root.partitionParent!!
        return route(root, vals) === leaf
    }

    /** Does a row with this key fit a partition bound (used when attaching a table that already has rows)? */
    fun fits(b: PartitionBound, key: List<Any?>): Boolean = matches(b, key)

    /** Does a row belong in [leaf] under the bounds from the root down (used to see whether an update moves a row)? */
    fun belongs(root: Table, leaf: Table, vals: Array<Any?>): Boolean = route(root, vals) === leaf

    /** The ways two bounds on the same key can overlap (null when they cannot). */
    fun overlap(a: PartitionBound, b: PartitionBound): Boolean = when {
        a is PartitionBound.Range && b is PartitionBound.Range -> rangeCompare(a.from, b.to) < 0 && rangeCompare(b.from, a.to) < 0
        a is PartitionBound.Values && b is PartitionBound.Values -> a.values.any { x -> b.values.any { y -> (x == null && y == null) || (x != null && y != null && TypeSupport.compare(x, y) == 0) } }
        a is PartitionBound.Hash && b is PartitionBound.Hash -> { val m = maxOf(a.modulus, b.modulus); val lo = minOf(a.modulus, b.modulus); (m % lo == 0) && (a.remainder % lo == b.remainder % lo) }
        else -> false
    }

    /** Orders two range ends (value lists with MIN / MAX markers). */
    fun rangeCompare(x: List<Any?>, y: List<Any?>): Int {
        for (i in x.indices) {
            val a = x[i]; val b = y[i]
            val c = when {
                a === b -> 0
                a === PartitionBound.MIN -> -1; b === PartitionBound.MIN -> 1
                a === PartitionBound.MAX -> 1; b === PartitionBound.MAX -> -1
                else -> TypeSupport.compare(a!!, b!!)
            }
            if (c != 0) return c
        }
        return 0
    }
}
