// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/**
 * `int2vector` and `oidvector`: arrays of one dimension whose first subscript is 0 and whose text form is the elements separated by spaces (`1 2 3`, no braces). Every array
 * function accepts them; casting one to an array of its element type keeps the elements and the lower bound.
 */
internal class VectorType(element: PgType, oid: Int, name: String) : ArrayType(element, oid, name) {
    override fun parse(input: String, session: Session): Any {
        val words = input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return ArrayList<Any?>()
        return ArrayValues.make(intArrayOf(words.size), intArrayOf(0), words.map { element.parse(it, session) })
    }

    @Suppress("UNCHECKED_CAST")
    override fun format(value: Any, session: Session): String = (value as List<Any?>).joinToString(" ") { element.format(it!!, session) }
    override fun encode(value: Any): ByteArray = format(value, Session.DEFAULT).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = parse(String(bytes, Charsets.UTF_8), Session.DEFAULT)

    companion object {
        val Int2Vector = VectorType(Int2, 22, "int2vector")
        val OidVector = VectorType(Oid, 30, "oidvector")
        /** A vector value from its elements: lower bound 0. */
        fun of(elements: List<Any?>): Any = if (elements.isEmpty()) ArrayList<Any?>() else ArrayValues.make(intArrayOf(elements.size), intArrayOf(0), elements)
    }
}
