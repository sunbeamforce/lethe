// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** Number of characters (code points), the length Postgres measures for `varchar(n)` and `char(n)`. */
private fun charLength(s: String) = s.codePointCount(0, s.length)

private fun codePointPrefix(s: String, n: Int): String = s.substring(0, s.offsetByCodePoints(0, n))

/** Shared by `varchar(n)` and `char(n)`: text with an optional character limit. */
internal abstract class LimitedText(oid: Int, name: String, val limit: Int?) : PgType(oid, name, -1) {
    /** An explicit cast (`x::varchar(3)`) silently cuts the value to the limit. */
    protected fun cut(value: String): String = if (limit == null || charLength(value) <= limit) value else codePointPrefix(value, limit)

    /**
     * Assignment (INSERT/UPDATE into a column): a value over the limit is an error, unless the extra characters are all spaces, which are
     * dropped (the SQL standard rule Postgres follows).
     */
    public fun assign(value: String): String {
        if (limit == null || charLength(value) <= limit) return pad(value)
        val kept = codePointPrefix(value, limit)
        if (value.substring(kept.length).all { it == ' ' }) return pad(kept)
        throw PgException.stringTooLong(name)
    }

    protected open fun pad(value: String): String = value

    final override fun format(value: Any, session: Session) = value as String
    final override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    final override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}

/** `varchar` and `varchar(n)`. */
internal class VarcharType(limit: Int? = null) : LimitedText(1043, "character varying", limit) {
    override fun parse(input: String, session: Session): Any = cut(Text.parse(input, session) as String)
    override fun toString() = if (limit == null) "varchar" else "varchar($limit)"
}

/** `char(n)` (bpchar): values are padded with spaces to n characters; an unconstrained `bpchar` keeps its input. */
internal class CharType(limit: Int? = 1) : LimitedText(1042, "character", limit) {
    override fun parse(input: String, session: Session): Any = pad(cut(Text.parse(input, session) as String))
    override fun pad(value: String): String {
        val l = limit ?: return value
        val len = charLength(value)
        return if (len >= l) value else value + " ".repeat(l - len)
    }
    override fun toString() = if (limit == null) "bpchar" else "char($limit)"
}
