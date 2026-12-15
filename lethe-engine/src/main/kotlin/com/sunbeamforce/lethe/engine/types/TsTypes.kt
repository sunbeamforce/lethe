// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** One position of a lexeme in a document, with the weight label A-D (3 = A ... 0 = D, the default). */
internal data class TsPos(val pos: Int, val weight: Int = 0)

internal data class TsLexeme(val text: String, val positions: List<TsPos>)

/** A `tsvector`: lexemes sorted bytewise, each with its (sorted, distinct) positions. */
internal class TsVectorValue(val lexemes: List<TsLexeme>) {
    override fun toString() = TsVector.render(this)
    override fun equals(other: Any?) = other is TsVectorValue && TsVector.render(this) == TsVector.render(other)
    override fun hashCode() = TsVector.render(this).hashCode()
}

/** A node of a `tsquery`. */
internal sealed class TsNode {
    /** An operand: [weights] is a bitmask of the labels it is limited to (0 = any), [prefix] for `:*`. */
    public data class Val(val text: String, val weights: Int = 0, val prefix: Boolean = false) : TsNode()
    public data class Not(val arg: TsNode) : TsNode()
    public data class And(val left: TsNode, val right: TsNode) : TsNode()
    public data class Or(val left: TsNode, val right: TsNode) : TsNode()
    /** `left <N> right`: [distance] positions apart (1 for `<->`). */
    public data class Phrase(val left: TsNode, val right: TsNode, val distance: Int) : TsNode()
}

/** A `tsquery`; [root] is null for the empty query. */
internal class TsQueryValue(val root: TsNode?) {
    override fun toString() = TsQuery.render(this)
    override fun equals(other: Any?) = other is TsQueryValue && root == other.root
    override fun hashCode() = root.hashCode()
}

internal object TsVector {
    private const val MAX_POS = 16383
    private val WEIGHTS = "DCBA"

    public fun cmp(a: String, b: String): Int = TypeSupport.compareCodePoints(a, b)

    /** Sorts lexemes bytewise and merges duplicates; positions are made distinct, ordered, and limited to 256 per lexeme as PostgreSQL does. */
    public fun build(items: List<TsLexeme>): TsVectorValue {
        val merged = java.util.TreeMap<String, MutableList<TsPos>>(Comparator { x, y -> cmp(x, y) })
        for (l in items) merged.getOrPut(l.text) { ArrayList() }.addAll(l.positions)
        return TsVectorValue(merged.map { (t, ps) ->
            val byPos = java.util.TreeMap<Int, Int>()
            for (p in ps) byPos.merge(minOf(p.pos, MAX_POS), p.weight) { old, new -> maxOf(old, new) }
            TsLexeme(t, byPos.entries.take(256).map { TsPos(it.key, it.value) })
        })
    }

    public fun quote(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "''") + "'"

    public fun render(v: TsVectorValue): String = v.lexemes.joinToString(" ") { l ->
        quote(l.text) + if (l.positions.isEmpty()) "" else l.positions.joinToString(",", ":") { p -> p.pos.toString() + (if (p.weight > 0) WEIGHTS[p.weight].toString() else "") }
    }

    public fun parse(input: String): TsVectorValue {
        val out = ArrayList<TsLexeme>(); var i = 0; val n = input.length
        fun syntax(): Nothing = throw PgException(SqlState.SYNTAX_ERROR, "syntax error in tsvector: \"$input\"")
        while (true) {
            while (i < n && input[i].isWhitespace()) i++
            if (i >= n) break
            val sb = StringBuilder()
            if (input[i] == '\'') {
                i++
                while (true) {
                    if (i >= n) syntax()
                    val c = input[i]
                    if (c == '\'') { if (i + 1 < n && input[i + 1] == '\'') { sb.append('\''); i += 2; continue }; i++; break }
                    if (c == '\\' && i + 1 < n) { sb.append(input[i + 1]); i += 2; continue }
                    sb.append(c); i++
                }
            } else {
                while (i < n && !input[i].isWhitespace() && input[i] != ':') { if (input[i] == '\\' && i + 1 < n) i++; sb.append(input[i]); i++ }
            }
            if (sb.isEmpty()) syntax()
            if (sb.toString().toByteArray(Charsets.UTF_8).size > 2046) throw PgException("54000", "word is too long (${sb.toString().toByteArray(Charsets.UTF_8).size} bytes, max 2046 bytes)")
            val positions = ArrayList<TsPos>()
            if (i < n && input[i] == ':') {
                i++
                while (true) {
                    val s = i
                    while (i < n && input[i].isDigit()) i++
                    if (s == i) syntax()
                    val p = input.substring(s, i).toBigInteger().let { if (it > MAX_POS.toBigInteger()) MAX_POS else it.toInt() }
                    if (p == 0) throw PgException(SqlState.SYNTAX_ERROR, "wrong position info in tsvector: \"$input\"")
                    var w = 0
                    while (i < n && input[i].uppercaseChar() in 'A'..'D') { w = maxOf(w, WEIGHTS.indexOf(input[i].uppercaseChar())); i++ }
                    positions += TsPos(p, w)
                    if (i < n && input[i] == ',') { i++; continue }
                    break
                }
            }
            if (i < n && !input[i].isWhitespace()) syntax()
            out += TsLexeme(sb.toString(), positions)
        }
        return build(out)
    }

    /** Positions of the lexemes of [q] matching [text] (by prefix when asked) with a weight in [weights] (0 = any). */
    public fun positionsOf(v: TsVectorValue, text: String, weights: Int, prefix: Boolean): List<Int>? {
        val hits = if (prefix) v.lexemes.filter { it.text.startsWith(text) } else v.lexemes.filter { it.text == text }
        if (hits.isEmpty()) return null
        val out = java.util.TreeSet<Int>()
        for (l in hits) {
            if (l.positions.isEmpty()) { if (weights == 0) out += 0; continue }
            for (p in l.positions) if (weights == 0 || (weights shr p.weight) and 1 == 1) out += p.pos
        }
        return if (out.isEmpty()) null else out.toList()
    }
}

internal object TsQuery {
    public fun render(q: TsQueryValue): String = q.root?.let { infix(it, 0) } ?: ""

    private fun prio(n: TsNode) = when (n) { is TsNode.Or -> 1; is TsNode.And -> 2; is TsNode.Phrase -> 3; is TsNode.Not -> 4; is TsNode.Val -> 5 }

    private fun operand(v: TsNode.Val): String {
        val sb = StringBuilder(TsVector.quote(v.text))
        if (v.weights != 0 || v.prefix) {
            sb.append(':')
            if (v.weights and 8 != 0) sb.append('A'); if (v.weights and 4 != 0) sb.append('B'); if (v.weights and 2 != 0) sb.append('C'); if (v.weights and 1 != 0) sb.append('D')
            if (v.prefix) sb.append('*')
        }
        return sb.toString()
    }

    private fun infix(n: TsNode, parent: Int): String = when (n) {
        is TsNode.Val -> operand(n)
        is TsNode.Not -> "!" + wrap(n.arg, 4)
        is TsNode.And -> wrap(n.left, 2, false) + " & " + wrap(n.right, 2, true)
        is TsNode.Or -> wrap(n.left, 1, false) + " | " + wrap(n.right, 1, true)
        is TsNode.Phrase -> wrap(n.left, 3, false) + (if (n.distance == 1) " <-> " else " <${n.distance}> ") + wrap(n.right, 3, true)
    }

    /** A child is parenthesised when it binds less tightly than its parent, or is the right-hand operand of an operator of the same strength (the tree is left-associative). */
    private fun wrap(child: TsNode, parentPrio: Int, right: Boolean = false): String {
        val needs = if (parentPrio == 4) child !is TsNode.Val && child !is TsNode.Not else prio(child) < parentPrio || (right && prio(child) == parentPrio && parentPrio == 3)
        return if (needs) "( " + infix(child, parentPrio) + " )" else infix(child, parentPrio)
    }

    public fun parse(input: String): TsQueryValue = Parser(input).run()

    private class Parser(val s: String) {
        var i = 0
        fun syntax(): Nothing = throw PgException(SqlState.SYNTAX_ERROR, "syntax error in tsquery: \"$s\"")
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun peek(): Char? { ws(); return s.getOrNull(i) }

        fun run(): TsQueryValue {
            if (peek() == null) return TsQueryValue(null)
            val e = or()
            if (peek() != null) syntax()
            return TsQueryValue(e)
        }

        fun or(): TsNode { var l = and(); while (peek() == '|') { i++; l = TsNode.Or(l, and()) }; return l }
        fun and(): TsNode { var l = phrase(); while (peek() == '&') { i++; l = TsNode.And(l, phrase()) }; return l }
        fun phrase(): TsNode {
            var l = unary()
            while (peek() == '<') {
                i++
                val d = if (s.startsWith("->", i)) { i += 2; 1 } else {
                    val st = i; while (i < s.length && s[i].isDigit()) i++
                    if (st == i || s.getOrNull(i) != '>') syntax()
                    val n = s.substring(st, i).toBigInteger(); i++
                    if (n > 16384.toBigInteger()) throw PgException("22023", "distance in phrase operator must be an integer value between zero and 16384 inclusive")
                    n.toInt()
                }
                l = TsNode.Phrase(l, unary(), d)
            }
            return l
        }
        fun unary(): TsNode = when (val c = peek()) {
            '!' -> { i++; TsNode.Not(unary()) }
            '(' -> { i++; val e = or(); if (peek() != ')') syntax(); i++; e }
            null -> syntax()
            else -> { if (c in "&|)<:") syntax(); operand() }
        }

        fun operand(): TsNode {
            ws()
            val sb = StringBuilder()
            if (s[i] == '\'') {
                i++
                while (true) {
                    if (i >= s.length) syntax()
                    val c = s[i]
                    if (c == '\'') { if (i + 1 < s.length && s[i + 1] == '\'') { sb.append('\''); i += 2; continue }; i++; break }
                    if (c == '\\' && i + 1 < s.length) { sb.append(s[i + 1]); i += 2; continue }
                    sb.append(c); i++
                }
            } else {
                while (i < s.length && !s[i].isWhitespace() && s[i] !in "&|!()<:") { if (s[i] == '\\' && i + 1 < s.length) i++; sb.append(s[i]); i++ }
            }
            if (sb.isEmpty()) syntax()
            var weights = 0; var prefix = false
            if (i < s.length && s[i] == ':') {
                i++
                while (i < s.length) {
                    val c = s[i]
                    when { c == '*' -> prefix = true; c.uppercaseChar() in 'A'..'D' -> weights = weights or (1 shl ("DCBA".indexOf(c.uppercaseChar()))); else -> break }
                    i++
                }
            }
            return TsNode.Val(sb.toString(), weights, prefix)
        }
    }
}

internal object TsVectorType : PgType(3614, "tsvector", -1) {
    override fun parse(input: String, session: Session): Any = TsVector.parse(input)
    override fun format(value: Any, session: Session) = TsVector.render(value as TsVectorValue)
    override fun encode(value: Any): ByteArray = format(value, Session.DEFAULT).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = TsVector.parse(String(bytes, Charsets.UTF_8))
}

internal object TsQueryType : PgType(3615, "tsquery", -1) {
    override fun parse(input: String, session: Session): Any = TsQuery.parse(input)
    override fun format(value: Any, session: Session) = TsQuery.render(value as TsQueryValue)
    override fun encode(value: Any): ByteArray = format(value, Session.DEFAULT).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = TsQuery.parse(String(bytes, Charsets.UTF_8))
}

/** `regconfig`: the name of a text search configuration. */
internal object RegConfig : PgType(3734, "regconfig", 4) {
    override fun parse(input: String, session: Session): Any {
        com.sunbeamforce.lethe.engine.PlScopes.session.get()?.let { s -> s.userTsConfig(input.trim())?.let { c -> return if (c.schema in s.relationPath()) c.name else c.schema + "." + c.name } }          // made by CREATE TEXT SEARCH CONFIGURATION
        val n = input.trim().removeSurrounding("\"").lowercase().removePrefix("pg_catalog.")
        if (n != "simple" && n != "english") throw PgException(SqlState.UNDEFINED_OBJECT, "text search configuration \"$input\" does not exist")
        return n
    }
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}
