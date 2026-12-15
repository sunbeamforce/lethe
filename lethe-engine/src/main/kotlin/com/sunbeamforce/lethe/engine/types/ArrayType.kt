// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** An array of [element]; the value is a `List<Any?>` (null elements allowed) when it has one dimension starting at 1, and a [PgArray] otherwise. */
internal open class ArrayType(val element: PgType, oidOverride: Int? = null, nameOverride: String? = null) : PgType(oidOverride ?: arrayOid(element), nameOverride ?: "${element.name}[]", -1) {
    public companion object {
        private val oids = mapOf(16 to 1000, 17 to 1001, 21 to 1005, 23 to 1007, 25 to 1009, 20 to 1016, 700 to 1021, 701 to 1022, 1043 to 1015, 1033 to 1034, 1042 to 1014, 1700 to 1231, 1082 to 1182,
            1114 to 1115, 1184 to 1185, 1186 to 1187, 2950 to 2951, 26 to 1028, 1083 to 1183, 2249 to 2287, 869 to 1041, 650 to 651, 829 to 1040, 774 to 775, 9_000_001 to 9_000_002, 9_000_003 to 9_000_004, 9_000_005 to 9_000_006, 9_000_007 to 9_000_008, 9_000_009 to 9_000_010, 4072 to 4073, 3904 to 3905, 3906 to 3907, 3908 to 3909, 3910 to 3911, 3912 to 3913, 3926 to 3927, 4451 to 6150, 4532 to 6151, 4533 to 6152, 4534 to 6153, 4535 to 6155, 4536 to 6157, 1560 to 1561, 1562 to 1563, 1266 to 1270, 790 to 791, 3220 to 3221, 28 to 1011, 5069 to 271, 5038 to 5039, 2970 to 2949, 142 to 143, 600 to 1017, 601 to 1018, 603 to 1020, 628 to 629, 718 to 719, 602 to 1019, 604 to 1027, 2206 to 2211, 4089 to 4090, 4096 to 4097, 24 to 1008, 2202 to 2207, 2203 to 2208, 2204 to 2209)
        public fun arrayOid(e: PgType) = oids[e.oid] ?: (e as? EnumType)?.arrayOid ?: (e as? RangeType)?.arrayOid ?: (e as? MultiRangeType)?.arrayOid ?: 2277
        /** The array type for a wire OID, or null. */
        public fun byOid(oid: Int): ArrayType? = oids.entries.firstOrNull { it.value == oid }?.let { PgTypes.byOid(it.key) }?.let { ArrayType(it) }
    }

    override fun parse(input: String, session: Session): Any {
        var s = input.trim()
        var declared: List<Pair<Int, Int>>? = null
        if (s.startsWith("[")) {
            val eq = s.indexOf('=')
            if (eq < 0) throw malformed(input, "Missing \"=\" after array dimensions.")
            val dims = ArrayList<Pair<Int, Int>>()
            val m = Regex("\\[\\s*(-?\\d+)\\s*(?::\\s*(-?\\d+)\\s*)?]").findAll(s.substring(0, eq)).toList()
            if (m.isEmpty() || m.sumOf { it.value.length } != s.substring(0, eq).trim().length) throw malformed(input, "Array value must start with \"{\" or dimension information.")
            for (x in m) { val lo = x.groupValues[1].toInt(); val hi = if (x.groupValues[2].isEmpty()) lo else x.groupValues[2].toInt(); dims += lo to hi }
            declared = dims; s = s.substring(eq + 1).trim()
        }
        if (!s.startsWith("{")) throw malformed(input, "Array value must start with \"{\" or dimension information.")
        val reader = Reader(s, input)
        val root = reader.brace()
        reader.skipSpaces()
        if (reader.i < s.length) throw malformed(input, "Junk after closing right brace.")
        val dims = ArrayList<Int>()
        // 17 reads braces that contain only empty braces (`{{}}`) as the empty array
        if (!(com.sunbeamforce.lethe.engine.PostgresVersion.default.isAtLeast17 && onlyEmptyBraces(root))) measure(root, 0, dims, input)
        val leaves = ArrayList<Leaf>(); flatten(root, leaves)
        val data = leaves.map { l -> if (l.isNull) null else element.parse(l.text, session) }
        if (dims.isEmpty() || data.isEmpty()) return ArrayList<Any?>()
        val lowers = IntArray(dims.size) { 1 }
        if (declared != null) {
            if (declared.size != dims.size || declared.indices.any { declared[it].second - declared[it].first + 1 != dims[it] }) throw malformed(input, "Specified array dimensions do not match array contents.")
            for (k in dims.indices) lowers[k] = declared[k].first
        }
        return ArrayValues.make(dims.toIntArray(), lowers, data)
    }

    private fun malformed(input: String, detail: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "malformed array literal: \"$input\"").withDetail(detail)

    /** The separator between elements in text form: `;` for `box`, `,` for every other type. */
    private val delim: Char get() = if (element === GBox) ';' else ','

    private class Leaf(val text: String, val isNull: Boolean)
    private class Node(val items: List<Any>)   // each item is a Node or a Leaf

    private inner class Reader(val s: String, val input: String) {
        var i = 0
        fun skipSpaces() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun brace(): Node {
            if (i >= s.length || s[i] != '{') throw malformed(input, "Unexpected array element.")
            i++
            val items = ArrayList<Any>()
            skipSpaces()
            if (i < s.length && s[i] == '}') { i++; return Node(items) }
            while (true) {
                skipSpaces()
                if (i >= s.length) throw malformed(input, "Unexpected end of input.")
                items += if (s[i] == '{') brace() else leaf()
                skipSpaces()
                if (i >= s.length) throw malformed(input, "Unexpected end of input.")
                if (s[i] == delim) { i++; continue }
                if (s[i] == '}') { i++; return Node(items) }
                throw malformed(input, "Unexpected array element.")
            }
        }
        fun leaf(): Leaf {
            val sb = StringBuilder()
            if (s[i] == '"') {
                i++
                while (true) {
                    if (i >= s.length) throw malformed(input, "Unexpected end of input.")
                    val c = s[i]
                    if (c == '\\') { i++; if (i >= s.length) throw malformed(input, "Unexpected end of input."); sb.append(s[i]); i++ }
                    else if (c == '"') { i++; break }
                    else { sb.append(c); i++ }
                }
                return Leaf(sb.toString(), false)
            }
            var lastNonSpace = 0
            while (i < s.length && s[i] != delim && s[i] != '}') {
                if (s[i] == '{') throw malformed(input, "Unexpected \"{\" character.")
                if (s[i] == '\\') { i++; if (i >= s.length) throw malformed(input, "Unexpected end of input."); sb.append(s[i]); i++; lastNonSpace = sb.length; continue }
                sb.append(s[i]); if (!s[i].isWhitespace()) lastNonSpace = sb.length; i++
            }
            val text = sb.substring(0, lastNonSpace)
            if (text.isEmpty()) throw malformed(input, "Unexpected \"${if (i < s.length) s[i] else ','}\" character.")
            return Leaf(text, text.equals("NULL", true))
        }
    }

    /** Fills [dims] with the sizes of the nested braces; every sibling must agree. */
    private fun measure(n: Node, depth: Int, dims: MutableList<Int>, input: String) {
        if (n.items.isEmpty()) { if (depth == 0) return; throw malformed(input, "Unexpected array element.") }
        if (dims.size <= depth) dims += n.items.size else if (dims[depth] != n.items.size) throw malformed(input, "Multidimensional arrays must have sub-arrays with matching dimensions.")
        val nested = n.items.count { it is Node }
        if (nested != 0 && nested != n.items.size) throw malformed(input, "Multidimensional arrays must have sub-arrays with matching dimensions.")
        for (c in n.items) if (c is Node) measure(c, depth + 1, dims, input)
        // all leaves must sit at the same depth: the number of dimensions seen so far must equal this depth + 1 for a leaf row
        if (nested == 0 && dims.size > depth + 1) throw malformed(input, "Multidimensional arrays must have sub-arrays with matching dimensions.")
    }

    private fun onlyEmptyBraces(n: Node): Boolean = n.items.size == 1 && n.items[0] is Node && (n.items[0] as Node).let { it.items.isEmpty() || onlyEmptyBraces(it) }

    private fun flatten(n: Node, out: MutableList<Leaf>) { for (c in n.items) if (c is Node) flatten(c, out) else out += c as Leaf }

    private fun elementText(v: Any?, session: Session): String =
        if (v == null) "NULL" else element.format(v, session).let { s -> if (s.isEmpty() || s.equals("NULL", true) || s.any { it == delim || it == '{' || it == '}' || it == '"' || it == '\\' || it.isWhitespace() }) "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else s }

    @Suppress("UNCHECKED_CAST")
    override fun format(value: Any, session: Session): String {
        val l = value as List<Any?>
        val dims = ArrayValues.dims(l); val lowers = ArrayValues.lowers(l)
        if (dims.isEmpty()) return "{}"
        val sb = StringBuilder()
        if (lowers.any { it != 1 }) { for (k in dims.indices) sb.append('[').append(lowers[k]).append(':').append(lowers[k] + dims[k] - 1).append(']'); sb.append('=') }
        var pos = 0
        fun level(d: Int) {
            sb.append('{')
            for (k in 0 until dims[d]) { if (k > 0) sb.append(delim); if (d == dims.size - 1) { sb.append(elementText(l[pos], session)); pos++ } else level(d + 1) }
            sb.append('}')
        }
        level(0)
        return sb.toString()
    }

    /** `array_send`: ndim, has-null flag, element OID, then (size, lower bound) per dimension and the length-prefixed elements. */
    @Suppress("UNCHECKED_CAST")
    override fun encode(value: Any): ByteArray {
        val l = value as List<Any?>
        val dims = ArrayValues.dims(l); val lowers = ArrayValues.lowers(l)
        val b = ByteArrayOutputStream(); val d = java.io.DataOutputStream(b)
        if (dims.isEmpty()) { d.writeInt(0); d.writeInt(0); d.writeInt(element.oid); return b.toByteArray() }
        d.writeInt(dims.size); d.writeInt(if (l.any { it == null }) 1 else 0); d.writeInt(element.oid)
        for (k in dims.indices) { d.writeInt(dims[k]); d.writeInt(lowers[k]) }
        for (v in l) if (v == null) d.writeInt(-1) else { val e = element.encode(v); d.writeInt(e.size); d.write(e) }
        return b.toByteArray()
    }

    override fun decode(bytes: ByteArray): Any {
        val b = ByteBuffer.wrap(bytes); val ndim = b.int; b.int; b.int
        if (ndim == 0) return ArrayList<Any?>()
        val dims = IntArray(ndim); val lowers = IntArray(ndim)
        for (k in 0 until ndim) { dims[k] = b.int; lowers[k] = b.int }
        val n = dims.fold(1) { x, y -> x * y }
        val data = List(n) { val len = b.int; if (len < 0) null else { val e = ByteArray(len); b.get(e); element.decode(e) } }
        return ArrayValues.make(dims, lowers, data)
    }
}
