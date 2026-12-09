// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** A `citext` value: text that compares, hashes and sorts without regard to ASCII case (the C collation's `lower`), and prints as written. */
internal class PgCitext(val text: String) : Comparable<PgCitext> {
    private val folded: String = lower(text)
    override fun equals(other: Any?) = other is PgCitext && folded == other.folded
    override fun hashCode() = folded.hashCode()
    override fun compareTo(other: PgCitext): Int = TypeSupport.compareCodePoints(folded, other.folded)
    override fun toString() = text
internal companion object { fun lower(s: String): String { val b = StringBuilder(s.length); for (c in s) b.append(if (c in 'A'..'Z') c + 32 else c); return b.toString() } }
}

/** The type the `citext` extension creates. The oid is fixed here (the server assigns one when the extension is created). */
internal object Citext : PgType(9_000_001, "citext", -1) {
    public const val ARRAY_OID = 9_000_002
    override fun parse(input: String, session: Session): Any = PgCitext(input)
    override fun format(value: Any, session: Session): String = (value as PgCitext).text
    override fun encode(value: Any): ByteArray = (value as PgCitext).text.toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = PgCitext(String(bytes, Charsets.UTF_8))
}
