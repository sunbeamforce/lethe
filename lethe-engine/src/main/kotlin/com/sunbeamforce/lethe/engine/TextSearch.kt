// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** The text search machinery: the default parser's tokens, the `simple` and `english` configurations, building tsvectors and tsqueries from text, and matching. */
internal object TextSearch {
    // ---- configurations -----------------------------------------------------------------------------------------------------------

    val configs = setOf("simple", "english")
    private val otherLanguages = setOf("danish", "dutch", "finnish", "french", "german", "hungarian", "italian", "norwegian", "portuguese", "romanian", "russian", "spanish", "swedish", "turkish")

    fun config(name: String): String {
        PlScopes.session.get()?.userTsConfig(name.trim())?.let { return it.base ?: "empty" }          // a configuration made by CREATE TEXT SEARCH CONFIGURATION behaves as the one it copies
        val n = name.trim().removeSurrounding("\"").lowercase().removePrefix("pg_catalog.")
        if (n !in configs) {
            if (n in otherLanguages) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "text search configuration \"$name\" is not supported by Lethe yet").withDetail("Only the simple and english configurations are available.")
            throw PgException(SqlState.UNDEFINED_OBJECT, "text search configuration \"$name\" does not exist")
        }
        return n
    }

    private val englishStop = setOf("i", "me", "my", "myself", "we", "our", "ours", "ourselves", "you", "your", "yours", "yourself", "yourselves", "he", "him", "his", "himself", "she", "her", "hers", "herself", "it", "its", "itself",
        "they", "them", "their", "theirs", "themselves", "what", "which", "who", "whom", "this", "that", "these", "those", "am", "is", "are", "was", "were", "be", "been", "being", "have", "has", "had", "having", "do", "does", "did", "doing",
        "a", "an", "the", "and", "but", "if", "or", "because", "as", "until", "while", "of", "at", "by", "for", "with", "about", "against", "between", "into", "through", "during", "before", "after", "above", "below", "to", "from", "up", "down",
        "in", "out", "on", "off", "over", "under", "again", "further", "then", "once", "here", "there", "when", "where", "why", "how", "all", "any", "both", "each", "few", "more", "most", "other", "some", "such", "no", "nor", "not", "only",
        "own", "same", "so", "than", "too", "very", "s", "t", "can", "will", "just", "don", "should", "now")

    // ---- the default parser ------------------------------------------------------------------------------------------------------

    class Token(val type: String, val text: String)

    private val hostLabel = "[\\p{L}\\p{N}](?:(?:[\\p{L}\\p{N}]|-(?=\\p{L}))*[\\p{L}\\p{N}])?"
    private val hostRe = Regex("$hostLabel(?:\\.$hostLabel)+")
    private val emailRe = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._%+-]*@$hostLabel(?:\\.$hostLabel)*\\.\\p{L}{2,}")
    private val protoRe = Regex("(?i)(?:https?|ftp)://")
    private val pathRe = Regex("/[^\\s<>\"]*")
    private val portRe = Regex(":\\d+")
    private val seg = "[\\p{L}\\p{N}_.~-]"
    private val fileRe = Regex("(?:\\.{1,2}/|/)$seg*(?:/$seg*)*|$seg+(?:/$seg*)+")
    private val tagRe = Regex("<!--.*?-->|</?[A-Za-z][^<>]*>|<[!?][^<>]*>", RegexOption.DOT_MATCHES_ALL)
    private val entityRe = Regex("&(?:#\\d+|#[xX][0-9a-fA-F]+|[A-Za-z][A-Za-z0-9]*);")
    private val numRe = Regex("[+-]?(?:\\d+(?:\\.\\d+)*(?:[eE][+-]?\\d+)?)")

    private fun wordType(s: String): String {
        val letters = s.any { it.isLetter() }; val digits = s.any { it.isDigit() }
        return when { letters && digits -> "numword"; letters -> if (s.all { it.code < 128 }) "asciiword" else "word"; else -> "uint" }
    }

    private fun wordChar(c: Char) = c.isLetterOrDigit()

    fun tokens(text: String): List<Token> {
        val out = ArrayList<Token>(); var i = 0; val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '<') { val m = tagRe.matchAt(text, i); if (m != null) { i += m.value.length; continue } }
            if (c == '&') { val m = entityRe.matchAt(text, i); if (m != null) { i += m.value.length; continue } }
            val signedNumber = (c == '+' || c == '-') && i + 1 < n && text[i + 1].isDigit()
            if ((c == '/' || c == '.') && !signedNumber) { val m = fileRe.matchAt(text, i); if (m != null && m.value.length > 1 && m.value.contains('/')) { out += Token("file", m.value); i += m.value.length; continue } }
            if (!wordChar(c) && !signedNumber) { i++; continue }
            var rest = i
            protoRe.matchAt(text, i)?.let { m -> out += Token("protocol", m.value); rest = i + m.value.length }
            val hasProto = rest != i
            if (!hasProto) {
                val em = emailRe.matchAt(text, i)
                if (em != null) { out += Token("email", em.value); i += em.value.length; continue }
            }
            val hostM = if (wordChar(text[rest])) hostRe.matchAt(text, rest) else null
            if (hostM != null) {
                val labels = hostM.value.split('.')
                val allNumeric = labels.all { l -> l.all { it.isDigit() } }
                val numericStart = labels[0].all { it.isDigit() } && !allNumeric
                val ipv4 = allNumeric && labels.size == 4
                var end = rest + hostM.value.length
                val port = portRe.matchAt(text, end)
                val withPort = port != null && (hasProto || pathRe.matchAt(text, end + port.value.length) != null)
                val hostText = hostM.value + (if (withPort) port!!.value else "")
                if (withPort) end += port!!.value.length
                val pathM = pathRe.matchAt(text, end)
                if (!numericStart && (!allNumeric || ipv4 && (pathM != null || hasProto))) {
                    if (pathM != null && (pathM.value.length > 1 || hasProto || true)) {
                        val pv = pathM.value
                        if (!allNumeric) out += Token("url", hostText + pv)
                        out += Token("host", hostText); if (pv.length > 1) out += Token("url_path", pv)
                        i = end + pv.length; continue
                    }
                    if (!allNumeric || ipv4) { out += Token("host", hostText); i = end; continue }
                }
            }
            val fm = if (!hasProto && wordChar(c)) fileRe.matchAt(text, i) else null
            if (fm != null && fm.value.contains('/') && !fm.value.startsWith("/")) { out += Token("file", fm.value); i += fm.value.length; continue }
            if (c.isDigit() || signedNumber) {
                val m = numRe.matchAt(text, i)
                if (m != null && (m.value.firstOrNull()?.let { it == '+' || it == '-' } == true || true)) {
                    val v = m.value; val after = i + v.length
                    if (after >= n || !wordChar(text[after])) {
                        val core = v.trimStart('+', '-')
                        val type = when { core.count { it == '.' } >= 2 -> "version"; core.contains('e') || core.contains('E') -> "sfloat"; core.contains('.') -> "float"; else -> "int" }
                        out += Token(type, if (type == "version") core else v); i = after; continue
                    }
                }
                if (signedNumber) { i++; continue }
            }
            // a run of letters and digits, possibly joined by hyphens into a compound
            var j = i
            while (j < n && (wordChar(text[j]) || (text[j] == '\u2019' && j > i && j + 1 < n && text[j + 1].isLetter()))) j++
            val parts = arrayListOf(text.substring(i, j)); var end = j
            if (parts[0].any { it.isLetter() }) {
                while (end + 1 < n && text[end] == '-' && wordChar(text[end + 1])) {
                    var k = end + 1
                    while (k < n && wordChar(text[k])) k++
                    val part = text.substring(end + 1, k)
                    if (!part.any { it.isLetter() } && parts.size < 2) break
                    parts += part; end = k
                }
            }
            if (parts.size == 1) out += Token(wordType(parts[0]), parts[0])
            else {
                val letterParts = parts.takeWhile { p -> p.any { it.isLetter() } }
                val whole = letterParts.joinToString("-")
                val t = wordType(whole.replace("-", ""))
                out += Token(when (t) { "asciiword" -> "asciihword"; "word" -> "hword"; else -> "numhword" }, whole)
                for (p in parts) out += Token(when (wordType(p)) { "asciiword" -> "hword_asciipart"; "word" -> "hword_part"; else -> "hword_numpart" }, p)
            }
            i = end
        }
        return out
    }

    /** Lower-casing as the C locale does it: only ASCII letters change. */
    fun lower(s: String): String { val sb = StringBuilder(s.length); for (c in s) sb.append(if (c in 'A'..'Z') c + 32 else c); return sb.toString() }

    private fun isNumeric(s: String) = s.all { it.isDigit() || it == '.' }

    private val stemmedTypes = setOf("asciiword", "word", "numword", "asciihword", "hword", "numhword", "hword_asciipart", "hword_part", "hword_numpart")
    private val simpleTypes = setOf("email", "url", "url_path", "host", "file", "version", "sfloat", "float", "int", "uint")

    /** What a token becomes under [config]: null for a token no dictionary handles (no position is used), empty for a stop word (a position is used), otherwise the lexeme. */
    fun lexeme(config: String, t: Token): String? {
        if (config == "empty") return null          // no mappings: no token is kept
        if (config == "simple") return if (t.type == "protocol" || t.type == "blank") null else lower(t.text)
        return when (t.type) {
            in stemmedTypes -> { val w = lower(t.text); if (w in englishStop) "" else EnglishStemmer.stem(w) }
            in simpleTypes -> lower(t.text)
            else -> null
        }
    }

    /** The lexemes of [text] with their positions (a stop word's position is used up), for to_tsvector. */
    fun analyze(config: String, text: String): List<Pair<String, Int>> = analyzeCounted(config, text).first

    /** The lexemes with their positions, and how many positions the text used (stop words use one each, though they are not kept). */
    fun analyzeCounted(config: String, text: String): Pair<List<Pair<String, Int>>, Int> {
        val out = ArrayList<Pair<String, Int>>(); var pos = 0
        for (t in tokens(text)) {
            val l = lexeme(config, t) ?: continue
            pos++
            if (l.isNotEmpty() && l.toByteArray(Charsets.UTF_8).size < 2047) out += l to pos
        }
        return out to pos
    }

    fun toTsVector(config: String, text: String): TsVectorValue = TsVector.build(analyze(config, text).map { (l, p) -> TsLexeme(l, listOf(TsPos(p))) })

    // ---- tsquery construction -----------------------------------------------------------------------------------------------------

    private fun and(a: TsNode?, b: TsNode?) = if (a == null) b else if (b == null) a else TsNode.And(a, b)
    private fun or(a: TsNode?, b: TsNode?) = if (a == null) b else if (b == null) a else TsNode.Or(a, b)

    /** The operand [v] as the lexemes its text turns into under [config]: nothing (a stop word), one operand, or several joined with `<->` as a phrase. */
    private fun operandNodes(config: String, v: TsNode.Val): TsNode? {
        val ls = analyze(config, v.text)
        if (ls.isEmpty()) return null
        var node: TsNode? = null; var prevPos = 0
        for ((l, p) in ls) {
            val leaf = TsNode.Val(l, v.weights, v.prefix)
            node = if (node == null) leaf else TsNode.Phrase(node, leaf, p - prevPos)
            prevPos = p
        }
        return node
    }

    /** A normalized subtree and the positions that vanished (stop words) just before and just after it, which a phrase operator adds to its distance. */
    private class Norm(val node: TsNode?, val lead: Int = 0, val trail: Int = 0)

    private fun norm(config: String, n: TsNode): Norm = when (n) {
        is TsNode.Val -> operandNodes(config, n).let { if (it == null) Norm(null) else Norm(it) }
        is TsNode.Not -> norm(config, n.arg).node?.let { Norm(TsNode.Not(it)) } ?: Norm(null)
        is TsNode.And -> Norm(and(norm(config, n.left).node, norm(config, n.right).node))
        is TsNode.Or -> Norm(or(norm(config, n.left).node, norm(config, n.right).node))
        is TsNode.Phrase -> {
            val l = norm(config, n.left); val r = norm(config, n.right)
            when {
                l.node != null && r.node != null -> Norm(TsNode.Phrase(l.node, r.node, n.distance + l.trail + r.lead), l.lead, r.trail)
                l.node != null -> Norm(l.node, l.lead, l.trail + n.distance)
                r.node != null -> Norm(r.node, n.distance + r.lead, r.trail)
                else -> Norm(null)
            }
        }
    }

    /** Applies the configuration to every operand of a parsed query and drops what vanished (stop words), as PostgreSQL does. */
    fun normalizeQuery(config: String, n: TsNode): TsNode? = norm(config, n).node

    fun toTsQuery(config: String, text: String): TsQueryValue = TsQueryValue(TsQuery.parse(text).root?.let { normalizeQuery(config, it) })

    fun plainToTsQuery(config: String, text: String): TsQueryValue {
        var node: TsNode? = null
        for ((l, _) in analyze(config, text)) node = and(node, TsNode.Val(l))
        return TsQueryValue(node)
    }

    fun phraseToTsQuery(config: String, text: String): TsQueryValue {
        var node: TsNode? = null; var prev = 0
        for ((l, p) in analyze(config, text)) { val leaf = TsNode.Val(l); node = if (node == null) leaf else TsNode.Phrase(node, leaf, p - prev); prev = p }
        return TsQueryValue(node)
    }

    /** `websearch_to_tsquery`: words are ANDed, `"quoted text"` is a phrase, `or` makes an alternative, a leading `-` negates; operators and punctuation mean nothing. */
    fun webSearchToTsQuery(config: String, text: String): TsQueryValue {
        val groups = ArrayList<TsNode?>(); var current: TsNode? = null
        var i = 0; val n = text.length
        fun flush() { groups += current; current = null }
        while (i < n) {
            val c = text[i]
            if (c.isWhitespace()) { i++; continue }
            var negate = false
            if (c == '-' && i + 1 < n && !text[i + 1].isWhitespace()) { negate = true; i++ }
            var node: TsNode? = null
            if (i < n && text[i] == '"') {
                val end = text.indexOf('"', i + 1).let { if (it < 0) n else it }
                node = phraseToTsQuery(config, text.substring(i + 1, end)).root; i = minOf(n, end + 1)
            } else {
                var j = i
                while (j < n && !text[j].isWhitespace() && text[j] != '"') j++
                val word = text.substring(i, j); i = j
                if (!negate && word.equals("or", ignoreCase = true)) { flush(); continue }
                node = norm(config, TsNode.Val(word)).node
            }
            if (node != null) current = and(current, if (negate) TsNode.Not(node) else node)
        }
        flush()
        var result: TsNode? = null
        for (g in groups) result = or(result, g)
        return TsQueryValue(result)
    }

    // ---- matching -----------------------------------------------------------------------------------------------------------------

    /** Positions at which [n] matches in [v] (a boolean match with no positions is `listOf(0)`...), or null when it does not match. */
    private fun eval(v: TsVectorValue, n: TsNode): List<Int>? = when (n) {
        is TsNode.Val -> TsVector.positionsOf(v, n.text, n.weights, n.prefix)
        is TsNode.Not -> if (eval(v, n.arg) == null) listOf(0) else null
        is TsNode.And -> { val l = eval(v, n.left); val r = eval(v, n.right); if (l != null && r != null) (l + r).distinct().sorted() else null }
        is TsNode.Or -> { val l = eval(v, n.left); val r = eval(v, n.right); if (l == null && r == null) null else ((l ?: emptyList()) + (r ?: emptyList())).distinct().sorted() }
        is TsNode.Phrase -> {
            val l = eval(v, n.left); val r = eval(v, n.right)
            if (l == null || r == null) null else { val rs = r.toSet(); val hits = l.map { it + n.distance }.filter { it in rs }; if (hits.isEmpty()) null else hits }
        }
    }

    /** Positions of every operand of the query that occur in [v] (for ranking and headlines), as the entries ordered by position: position, weight, which operand. */
    class Hit(val pos: Int, val weight: Int, val item: Int)

    fun operands(n: TsNode?): List<TsNode.Val> = when (n) {
        null -> emptyList(); is TsNode.Val -> listOf(n); is TsNode.Not -> operands(n.arg)
        is TsNode.And -> operands(n.left) + operands(n.right); is TsNode.Or -> operands(n.left) + operands(n.right); is TsNode.Phrase -> operands(n.left) + operands(n.right)
    }

    fun matches(v: TsVectorValue, q: TsQueryValue): Boolean = q.root?.let { eval(v, it) != null } ?: false
}
