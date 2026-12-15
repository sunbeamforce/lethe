// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** An `ltree` value: a path of labels (letters, digits, `_` and `-`). The order is level by level, a label by its bytes, a shorter path before a longer one it begins. */
internal class PgLtree(val labels: List<String>) : Comparable<PgLtree> {
    override fun equals(other: Any?) = other is PgLtree && labels == other.labels
    override fun hashCode() = labels.hashCode()
    override fun toString() = labels.joinToString(".")
    override fun compareTo(other: PgLtree): Int {
        for (i in 0 until minOf(labels.size, other.labels.size)) { val c = compareLabels(labels[i], other.labels[i]); if (c != 0) return c }
        return labels.size.compareTo(other.labels.size)
    }
    fun isPrefixOf(o: PgLtree) = labels.size <= o.labels.size && labels.indices.all { labels[it] == o.labels[it] }
    companion object {
        fun compareLabels(a: String, b: String): Int {
            val x = a.toByteArray(Charsets.UTF_8); val y = b.toByteArray(Charsets.UTF_8)
            val c = java.util.Arrays.compareUnsigned(x, y)
            return c
        }
        private fun ok(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
        fun syntax(what: String, pos: Int?): Nothing = throw PgException(SqlState.SYNTAX_ERROR, if (pos != null) "$what syntax error at character $pos" else "$what syntax error")
        fun parse(s: String): PgLtree {
            if (s.isEmpty()) return PgLtree(emptyList())
            val out = ArrayList<String>(); var i = 0
            while (true) {
                val start = i
                while (i < s.length && ok(s[i])) i++
                if (i == start) syntax("ltree", if (i < s.length) i + 1 else null)
                if (i - start > 1000) throw PgException("42622", "label string is too long")
                out += s.substring(start, i)
                if (i == s.length) break
                if (s[i] != '.') syntax("ltree", i + 1)
                i++
                if (i == s.length) syntax("ltree", null)
            }
            return PgLtree(out)
        }
    }
}

/** One alternative of an lquery level: a label with the modifiers `*` (any label that begins with it), `@` (ignore case) and `%` (match whole words, split at `_`). */
internal class LqVariant(val label: String, val prefix: Boolean, val ignoreCase: Boolean, val words: Boolean) {
    fun matches(l: String): Boolean {
        val a = if (ignoreCase) l.lowercase() else l; val b = if (ignoreCase) label.lowercase() else label
        if (!words) return if (prefix) a.startsWith(b) else a == b
        val have = a.split('_')          // every word of the pattern must be a word of the label, in any order
        return b.split('_').all { w -> have.any { h -> if (prefix) h.startsWith(w) else h == w } }
    }
    override fun toString() = label + (if (words) "%" else "") + (if (ignoreCase) "@" else "") + (if (prefix) "*" else "")
}

/** A level of an lquery: either a wildcard `*{low,high}` (high -1 for no limit) or [variants], optionally [negated]. */
internal class LqLevel(val low: Int, val high: Int, val variants: List<LqVariant>, val negated: Boolean) {
    val wildcard get() = variants.isEmpty()
    fun matches(l: String): Boolean = variants.any { it.matches(l) } != negated
    override fun toString(): String = if (wildcard) "*" + when { low == high -> "{$low}"; low == 0 && high < 0 -> ""; high < 0 -> "{$low,}"; low == 0 -> "{,$high}"; else -> "{$low,$high}" }
        else (if (negated) "!" else "") + variants.joinToString("|")
}

/** An `lquery` value: a pattern of levels matched against an ltree. */
internal class PgLquery(val levels: List<LqLevel>) {
    override fun equals(other: Any?) = other is PgLquery && toString() == other.toString()
    override fun hashCode() = toString().hashCode()
    override fun toString() = levels.joinToString(".")

    fun matches(t: PgLtree): Boolean {
        val memo = HashMap<Long, Boolean>()
        fun go(qi: Int, ti: Int): Boolean {
            val key = qi.toLong() * 100_003L + ti
            memo[key]?.let { return it }
            val r: Boolean = if (qi == levels.size) ti == t.labels.size else {
                val q = levels[qi]
                if (q.wildcard) {
                    var found = false
                    val max = if (q.high < 0) t.labels.size - ti else minOf(q.high, t.labels.size - ti)
                    var n = q.low
                    while (n <= max && !found) { if (go(qi + 1, ti + n)) found = true; n++ }
                    found
                } else ti < t.labels.size && q.matches(t.labels[ti]) && go(qi + 1, ti + 1)
            }
            memo[key] = r
            return r
        }
        return go(0, 0)
    }

    companion object {
        private fun ok(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
        fun parse(s: String): PgLquery {
            if (s.isEmpty()) PgLtree.syntax("lquery", null)
            val levels = ArrayList<LqLevel>(); var i = 0
            while (true) {
                if (i >= s.length) PgLtree.syntax("lquery", null)
                var negated = false
                if (s[i] == '!') { negated = true; i++ }
                if (i < s.length && s[i] == '*') {
                    if (negated) PgLtree.syntax("lquery", i + 1)
                    i++
                    var low = 0; var high = -1
                    if (i < s.length && s[i] == '*') i++          // a second star is ignored
                    if (i < s.length && s[i] == '{') {
                        i++
                        fun number(): Int? {
                            val st = i; while (i < s.length && s[i].isDigit()) i++
                            if (st == i) return null
                            val v = s.substring(st, i).toLongOrNull() ?: throw PgException("54000", "lquery syntax error")
                            if (v > 65535) throw PgException("54000", "lquery syntax error")
                            return v.toInt()
                        }
                        val a = number()
                        if (i < s.length && s[i] == ',') {
                            i++
                            val b = number()
                            low = a ?: 0; high = b ?: -1
                            if (a == null && b == null) PgLtree.syntax("lquery", i + 1)
                        } else { if (a == null) PgLtree.syntax("lquery", i + 1); low = a; high = a }
                        if (i >= s.length) PgLtree.syntax("lquery", null)
                        if (s[i] != '}') PgLtree.syntax("lquery", i + 1)
                        i++
                        if (high >= 0 && low > high) PgLtree.syntax("lquery", null)
                    }
                    levels += LqLevel(low, high, emptyList(), false)
                } else {
                    val variants = ArrayList<LqVariant>()
                    while (true) {
                        val st = i; while (i < s.length && ok(s[i])) i++
                        if (st == i) PgLtree.syntax("lquery", if (i < s.length) i + 1 else null)
                        if (i - st > 1000) throw PgException("42622", "label string is too long")
                        val label = s.substring(st, i)
                        var prefix = false; var ic = false; var words = false
                        while (i < s.length && (s[i] == '*' || s[i] == '@' || s[i] == '%')) { when (s[i]) { '*' -> prefix = true; '@' -> ic = true; else -> words = true }; i++ }
                        variants += LqVariant(label, prefix, ic, words)
                        if (i < s.length && s[i] == '|') { i++; continue }
                        break
                    }
                    levels += LqLevel(0, 0, variants, negated)
                }
                if (i == s.length) break
                if (s[i] != '.') PgLtree.syntax("lquery", i + 1)
                i++
            }
            return PgLquery(levels)
        }
    }
}

/** An `ltxtquery`: a boolean expression whose operands are labels (with the lquery modifiers) that must occur in an ltree. */
internal sealed class LtxNode {
    class Operand(val variant: LqVariant) : LtxNode()
    class Not(val arg: LtxNode) : LtxNode()
    class And(val l: LtxNode, val r: LtxNode) : LtxNode()
    class Or(val l: LtxNode, val r: LtxNode) : LtxNode()
}

internal class PgLtxtquery(val root: LtxNode) {
    override fun equals(other: Any?) = other is PgLtxtquery && toString() == other.toString()
    override fun hashCode() = toString().hashCode()
    override fun toString(): String = print(root)
    private fun print(n: LtxNode): String = when (n) {
        is LtxNode.Operand -> n.variant.toString()
        is LtxNode.Not -> if (n.arg is LtxNode.Operand) "!" + print(n.arg) else "!( " + print(n.arg) + " )"
        is LtxNode.And -> child(n.l, n) + " & " + child(n.r, n)
        is LtxNode.Or -> child(n.l, n) + " | " + child(n.r, n)
    }
    private fun child(c: LtxNode, parent: LtxNode): String = if ((c is LtxNode.Or && (parent is LtxNode.And || parent is LtxNode.Or)) ) "( " + print(c) + " )" else print(c)

    fun matches(t: PgLtree): Boolean = eval(root, t)
    private fun eval(n: LtxNode, t: PgLtree): Boolean = when (n) {
        is LtxNode.Operand -> t.labels.any { n.variant.matches(it) }
        is LtxNode.Not -> !eval(n.arg, t)
        is LtxNode.And -> eval(n.l, t) && eval(n.r, t)
        is LtxNode.Or -> eval(n.l, t) || eval(n.r, t)
    }

    private class Parser(val s: String) {
        var i = 0
        fun skip() { while (i < s.length && s[i] == ' ') i++ }
        fun fail(operand: Boolean): Nothing = throw PgException(SqlState.SYNTAX_ERROR, if (operand) "operand syntax error" else "syntax error")
        fun unary(): LtxNode {
            skip()
            if (i >= s.length) fail(true)
            if (s[i] == '!') { i++; return LtxNode.Not(unary()) }
            if (s[i] == '(') {
                i++; val e = orExpr(); skip()
                if (i >= s.length || s[i] != ')') fail(false)
                i++; return e
            }
            val st = i; while (i < s.length && PgLtxtquery.ok(s[i])) i++
            if (st == i) fail(true)
            val label = s.substring(st, i); var prefix = false; var ic = false; var words = false
            while (i < s.length && (s[i] == '*' || s[i] == '@' || s[i] == '%')) { when (s[i]) { '*' -> prefix = true; '@' -> ic = true; else -> words = true }; i++ }
            return LtxNode.Operand(LqVariant(label, prefix, ic, words))
        }
        fun andExpr(): LtxNode { var l = unary(); while (true) { skip(); if (i < s.length && s[i] == '&') { i++; l = LtxNode.And(l, unary()) } else return l } }
        fun orExpr(): LtxNode { var l = andExpr(); while (true) { skip(); if (i < s.length && s[i] == '|') { i++; l = LtxNode.Or(l, andExpr()) } else return l } }
        fun whole(): LtxNode { val e = orExpr(); skip(); if (i < s.length) fail(false); return e }
    }

    companion object {
        internal fun ok(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
        fun parse(s: String): PgLtxtquery = PgLtxtquery(Parser(s).whole())
    }
}

/** The types the `ltree` extension creates; like [Citext] their oids are fixed here. */
internal object LtreeType : PgType(9_000_005, "ltree", -1) {
    public const val ARRAY_OID = 9_000_006
    override fun parse(input: String, session: Session): Any = PgLtree.parse(input)
    override fun format(value: Any, session: Session): String = value.toString()
    override fun encode(value: Any): ByteArray = byteArrayOf(1) + value.toString().toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = PgLtree.parse(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
}
internal object LqueryType : PgType(9_000_007, "lquery", -1) {
    public const val ARRAY_OID = 9_000_008
    override fun parse(input: String, session: Session): Any = PgLquery.parse(input)
    override fun format(value: Any, session: Session): String = value.toString()
    override fun encode(value: Any): ByteArray = byteArrayOf(1) + value.toString().toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = PgLquery.parse(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
}
internal object LtxtqueryType : PgType(9_000_009, "ltxtquery", -1) {
    public const val ARRAY_OID = 9_000_010
    override fun parse(input: String, session: Session): Any = PgLtxtquery.parse(input)
    override fun format(value: Any, session: Session): String = value.toString()
    override fun encode(value: Any): ByteArray = byteArrayOf(1) + value.toString().toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = PgLtxtquery.parse(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
}
