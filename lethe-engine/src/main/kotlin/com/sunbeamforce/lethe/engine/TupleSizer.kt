// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.HeapLayout
import com.sunbeamforce.lethe.engine.types.*

/** The size in bytes PostgreSQL stores a row in (ADR 0016): header, null bitmap, aligned column data. Approximate for types whose stored form is not simply their value. */
internal object TupleSizer {
    private fun alignOf(t: PgType): Int = when {
        t === Uuid -> 1
        t.typlen == 1 -> 1
        t.typlen == 2 -> 2
        t.typlen == 4 || t.typlen == 6 -> 4
        t.typlen >= 8 || t.typlen == 12 -> 8
        t.typlen == -1 -> if (t === Text || t is VarcharType || t is CharType) 4 else if (t === Bytea || t is NumericType) 4 else 8
        else -> 4
    }

    /** Stored length of a variable-length value: a 1-byte header when the data is short (up to 126 bytes), 4 bytes (aligned) otherwise. */
    private fun varlena(dataLen: Int, offset: Int): Pair<Int, Int> =
        if (dataLen + 1 <= 127) offset + 1 + dataLen to 1 else { val start = HeapLayout.align(offset, 4); start + 4 + dataLen to 4 }

    internal fun dataLength(t: PgType, v: Any): Int = dataLen(t, v)

    private fun dataLen(t: PgType, v: Any): Int = when {
        v is String -> v.toByteArray(Charsets.UTF_8).size
        v is ByteArray -> v.size
        v is PgInet -> 2 + v.addr.size          // the family and the mask length, then the address bytes
        v is PgNumeric.Finite -> { val digits = v.value.abs().stripTrailingZeros().let { b -> val intDigits = (b.precision() - b.scale()).coerceAtLeast(0); val ndInt = (intDigits + 3) / 4; val ndFrac = (b.scale().coerceAtLeast(0) + 3) / 4; ndInt + ndFrac }
            2 + 2 * digits }
        else -> v.toString().length
    }

    fun size(columns: List<Column>, values: Array<Any?>): Int {
        val anyNull = values.any { it == null }
        var off = 23 + if (anyNull) (values.size + 7) / 8 else 0
        off = HeapLayout.maxAlign(off)
        var widest = -1
        val lens = IntArray(values.size)
        for ((i, c) in columns.withIndex()) {
            val v = values.getOrNull(i) ?: continue
            if (c.type.typlen > 0) { off = HeapLayout.align(off, alignOf(c.type)) + c.type.typlen; continue }
            val dl = dataLen(c.type, v); lens[i] = dl
            off = varlena(dl, off).first
        }
        // over the TOAST threshold the largest values are compressed or moved out of line; model them as 18-byte pointers until the tuple fits
        if (off > HeapLayout.TOAST_THRESHOLD) {
            var total = off
            val order = lens.indices.filter { lens[it] > 18 }.sortedByDescending { lens[it] }
            for (i in order) { if (total <= HeapLayout.TOAST_THRESHOLD) break; total -= lens[i] + (if (lens[i] + 1 <= 127) 1 else 4) - 18 + 0 }
            off = total.coerceAtLeast(24)
        }
        return off
    }
}
