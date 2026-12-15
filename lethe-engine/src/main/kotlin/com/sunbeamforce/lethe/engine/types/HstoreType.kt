// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** An `hstore` value: distinct keys with text or null values, kept in the order the type stores them (shorter keys first, then by bytes). */
internal class PgHstore(pairs: Map<String, String?>) : Comparable<PgHstore> {
    val map: Map<String, String?> = pairs.entries.sortedWith { a, b -> keyOrder(a.key, b.key) }.associate { it.key to it.value }
    val keys: List<String> get() = map.keys.toList()
    override fun equals(other: Any?) = other is PgHstore && map == other.map
    override fun hashCode() = map.hashCode()
    override fun toString(): String = map.entries.joinToString(", ") { (k, v) -> quote(k) + "=>" + (v?.let { quote(it) } ?: "NULL") }

    /** The order of `hstore_cmp`: fewer pairs first, then the keys and values read in storage order as bytes. */
    override fun compareTo(other: PgHstore): Int {
        val a = bytes(this); val b = bytes(other)
        val c = java.util.Arrays.compareUnsigned(a, b)
        if (c != 0) return c
        if (map.size != other.map.size) return map.size.compareTo(other.map.size)
        for ((x, y) in map.entries.zip(other.map.entries)) {
            val kc = keyOrder(x.key, y.key); if (kc != 0) return kc
            if ((x.value == null) != (y.value == null)) return if (x.value == null) 1 else -1
        }
        return 0
    }

    internal companion object {
        fun keyOrder(a: String, b: String): Int {
            val x = a.toByteArray(Charsets.UTF_8); val y = b.toByteArray(Charsets.UTF_8)
            return if (x.size != y.size) x.size.compareTo(y.size) else java.util.Arrays.compareUnsigned(x, y)
        }
        private fun bytes(h: PgHstore): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            for ((k, v) in h.map) { out.write(k.toByteArray(Charsets.UTF_8)); if (v != null) out.write(v.toByteArray(Charsets.UTF_8)) }
            return out.toByteArray()
        }
        fun quote(s: String): String { val sb = StringBuilder("\""); for (c in s) { if (c == '"' || c == '\\') sb.append('\\'); sb.append(c) }; return sb.append('"').toString() }

        /** Reads `key => value, ...`; a repeated key keeps its first value. */
        fun parse(input: String): PgHstore {
            val out = LinkedHashMap<String, String?>(); val n = input.length; var i = 0
            fun bad(): Nothing = throw PgException("42601", "syntax error in hstore: unexpected end of string")
            fun skip() { while (i < n && input[i].isWhitespace()) i++ }
            /** A quoted or bare word; a bare word stops at whitespace, a comma, or (for keys) an equals sign. */
            fun word(isKey: Boolean): Pair<String, Boolean> {
                if (i >= n) bad()
                val sb = StringBuilder()
                if (input[i] == '"') {
                    i++
                    while (true) {
                        if (i >= n) bad()
                        val c = input[i++]
                        if (c == '"') break
                        if (c == '\\') { if (i >= n) bad(); sb.append(input[i++]) } else sb.append(c)
                    }
                    return sb.toString() to true
                }
                while (i < n) {
                    val c = input[i]
                    if (c.isWhitespace() || c == ',' || (isKey && c == '=')) break
                    if (c == '\\') { i++; if (i >= n) bad(); sb.append(input[i++]); continue }
                    sb.append(c); i++
                }
                if (sb.isEmpty()) bad()
                return sb.toString() to false
            }
            skip()
            while (i < n) {
                val (k, _) = word(true); skip()
                if (i + 1 >= n || input[i] != '=' || input[i + 1] != '>') bad()
                i += 2; skip()
                val (v, quoted) = word(false)
                out.putIfAbsent(k, if (!quoted && v.equals("null", ignoreCase = true)) null else v)
                skip()
                if (i < n) { if (input[i] != ',') bad(); i++; skip() }
            }
            return PgHstore(out)
        }
    }
}

/** The type the `hstore` extension creates; like [Citext] its oid is fixed here. */
internal object Hstore : PgType(9_000_003, "hstore", -1) {
    public const val ARRAY_OID = 9_000_004
    override fun parse(input: String, session: Session): Any = PgHstore.parse(input)
    override fun format(value: Any, session: Session): String = value.toString()
    override fun encode(value: Any): ByteArray = value.toString().toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = PgHstore.parse(String(bytes, Charsets.UTF_8))
}
