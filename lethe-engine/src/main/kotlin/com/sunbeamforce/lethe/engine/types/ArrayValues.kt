// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/**
 * A multi-dimensional array, or a one-dimensional one whose lower bound is not 1. It is the flat list of its elements in row-major order, so code that
 * only walks elements (unnest, ANY, containment, array_to_string) needs no special case; [dims] and [lowers] say how the elements are arranged.
 */
internal class PgArray(val dims: IntArray, val lowers: IntArray, private val data: List<Any?>) : AbstractList<Any?>() {
    override val size: Int get() = data.size
    override fun get(index: Int): Any? = data[index]
    override fun equals(other: Any?): Boolean = other is PgArray && dims.contentEquals(other.dims) && lowers.contentEquals(other.lowers) && data == other.data
    override fun hashCode(): Int = 31 * (31 * dims.contentHashCode() + lowers.contentHashCode()) + data.hashCode()
}

internal object ArrayValues {
    /** Sizes per dimension; an empty array has none. */
    public fun dims(v: List<*>): IntArray = if (v is PgArray) v.dims else if (v.isEmpty()) IntArray(0) else intArrayOf(v.size)
    public fun lowers(v: List<*>): IntArray = if (v is PgArray) v.lowers else if (v.isEmpty()) IntArray(0) else intArrayOf(1)
    public fun ndim(v: List<*>): Int = dims(v).size

    /** Builds the value: empty is the plain empty list, one dimension from 1 is a plain list, anything else a [PgArray]. */
    public fun make(dims: IntArray, lowers: IntArray, data: List<Any?>): List<Any?> = when {
        data.isEmpty() || dims.isEmpty() -> ArrayList()
        dims.size == 1 && lowers[0] == 1 -> if (data is PgArray) ArrayList(data) else data
        else -> PgArray(dims, lowers, if (data is PgArray) ArrayList(data) else data)
    }

    /** The nested structure of the array: the innermost rows hold `leaf(element)`, each level is wrapped with [wrap]. An empty array is `wrap(empty)`. */
    public fun <T> nest(v: List<*>, wrap: (List<T>) -> T, leaf: (Any?) -> T): T {
        val dims = dims(v)
        if (dims.isEmpty()) return wrap(emptyList())
        var pos = 0
        fun level(d: Int): T = wrap(List(dims[d]) { if (d == dims.size - 1) leaf(v[pos++]) else level(d + 1) })
        return level(0)
    }

    public fun map(v: List<*>, f: (Any?) -> Any?): List<Any?> = make(dims(v), lowers(v), v.map(f))

    /** Same elements, other arrangement. */
    public fun withShape(v: List<*>, dims: IntArray, lowers: IntArray): List<Any?> = make(dims, lowers, if (v is PgArray) ArrayList(v) else v as List<Any?>)

    /** The ordering `array_cmp` uses: elements in order (a null sorts after every value), then the element counts, then the shape. */
    public fun compare(a: List<*>, b: List<*>, elem: (Any, Any) -> Int): Int {
        var i = 0; var c = 0
        while (c == 0 && i < a.size && i < b.size) {
            val p = a[i]; val q = b[i]
            c = when { p == null && q == null -> 0; p == null -> 1; q == null -> -1; else -> elem(p, q) }
            i++
        }
        if (c != 0) return c
        if (a.size != b.size) return a.size.compareTo(b.size)
        val da = dims(a); val db = dims(b)
        if (da.size != db.size) return da.size.compareTo(db.size)
        for (k in da.indices) if (da[k] != db[k]) return da[k].compareTo(db[k])
        val la = lowers(a); val lb = lowers(b)
        for (k in la.indices) if (la[k] != lb[k]) return la[k].compareTo(lb[k])
        return 0
    }
}
