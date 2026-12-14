// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** The `pg_trgm` extension: trigram sets, `similarity`, `word_similarity`, `strict_word_similarity`, `show_trgm`, the limits and the operators built on them. */
internal object Trigrams {
    private fun installed() = PlScopes.session.get()?.db?.extensions?.containsKey("pg_trgm") == true

    /** The words of [s] (runs of letters and digits, lower-cased), each padded with two spaces in front and one behind, as the trigram extraction sees them. */
    private fun words(s: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder()
        fun flush() { if (sb.isNotEmpty()) { out += "  " + sb.toString().lowercase() + " "; sb.setLength(0) } }
        val ascii = TextCollation.isBytewise(null)          // in the C locale only ASCII letters and digits are word characters
        var i = 0
        while (i < s.length) { val cp = s.codePointAt(i); if (if (ascii) (cp < 128 && Character.isLetterOrDigit(cp)) else Character.isLetterOrDigit(cp)) sb.appendCodePoint(if (ascii) Character.toLowerCase(cp).let { if (cp < 128) it else cp } else cp) else flush(); i += Character.charCount(cp) }
        flush()
        return out
    }

    /** The trigrams of every word in order (with repeats), and for each the index of its word and whether it is the first or last of that word. */
    private class Seq(val grams: List<String>, val wordStart: BooleanArray, val wordEnd: BooleanArray)
    private fun sequence(s: String): Seq {
        val grams = ArrayList<String>(); val starts = ArrayList<Boolean>(); val ends = ArrayList<Boolean>()
        for (w in words(s)) {
            val cps = w.codePoints().toArray()
            for (i in 0..cps.size - 3) { grams += String(cps, i, 3); starts += (i == 0); ends += (i == cps.size - 3) }
        }
        return Seq(grams, starts.toBooleanArray(), ends.toBooleanArray())
    }
    fun trigrams(s: String): Set<String> = sequence(s).grams.toCollection(java.util.TreeSet())

    fun similarity(a: String, b: String): Float {
        val x = trigrams(a); val y = trigrams(b)
        if (x.isEmpty() || y.isEmpty()) return 0f
        val common = x.count { it in y }
        return common.toFloat() / (x.size + y.size - common).toFloat()
    }

    /** The best similarity between the trigrams of [a] and a run of consecutive trigrams of [b]; with [strict] the run starts at the beginning of a word and ends at the end of one. */
    fun wordSimilarity(a: String, b: String, strict: Boolean): Float {
        val x = trigrams(a); val q = sequence(b)
        if (x.isEmpty() || q.grams.isEmpty()) return 0f
        var best = 0f
        for (i in q.grams.indices) {
            if (strict && !q.wordStart[i]) continue
            val seen = HashSet<String>(); var common = 0
            for (j in i until q.grams.size) {
                val g = q.grams[j]
                if (seen.add(g) && g in x) common++
                if (strict && !q.wordEnd[j]) continue
                val sim = common.toFloat() / (x.size + seen.size - common).toFloat()
                if (sim > best) best = sim
            }
        }
        return best
    }

    private fun limit(c: EvalContext, name: String, default: Float): Float =
        (c.env as? EngineSession)?.settingsSnapshot()?.get(name)?.toFloatOrNull() ?: default

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (!installed()) return null
        fun text(i: Int) = if (args[i].type === UnknownType || TypeSupport.isTextLike(args[i].type)) a.coerce(args[i], Text) else noFn(name, args)
        fun two() { if (args.size != 2) noFn(name, args) }
        return when (name) {
            "similarity" -> { two(); BCall(Float4, listOf(text(0), text(1)), true, name) { v, _ -> similarity(v[0] as String, v[1] as String) } }
            "word_similarity" -> { two(); BCall(Float4, listOf(text(0), text(1)), true, name) { v, _ -> wordSimilarity(v[0] as String, v[1] as String, false) } }
            "strict_word_similarity" -> { two(); BCall(Float4, listOf(text(0), text(1)), true, name) { v, _ -> wordSimilarity(v[0] as String, v[1] as String, true) } }
            "similarity_dist" -> { two(); BCall(Float4, listOf(text(0), text(1)), true, name) { v, _ -> 1f - similarity(v[0] as String, v[1] as String) } }
            "similarity_op" -> { two(); BCall(Bool, listOf(text(0), text(1)), true, name) { v, c -> similarity(v[0] as String, v[1] as String) >= limit(c, "pg_trgm.similarity_threshold", 0.3f) } }
            "show_trgm" -> { if (args.size != 1) noFn(name, args); BCall(ArrayType(Text), listOf(text(0)), true, name) { v, _ -> trigrams(v[0] as String).toList() } }
            "show_limit" -> { if (args.isNotEmpty()) noFn(name, args); BCall(Float4, emptyList(), true, name) { _, c -> limit(c, "pg_trgm.similarity_threshold", 0.3f) } }
            "set_limit" -> { if (args.size != 1) noFn(name, args); BCall(Float4, listOf(a.coerce(args[0], Float4)), true, name) { v, c ->
                val x = v[0] as Float
                if (x < 0 || x > 1) throw PgException("22023", "wrong limit, should be between 0 and 1")
                (c.env as EngineSession).applyFunctionSetting("pg_trgm.similarity_threshold", x.toString().removeSuffix(".0").let { if (it.isEmpty()) "0" else it }); x } }
            else -> null
        }
    }

    /** The `pg_trgm` operators on two texts, or null when [op] is not one of them or the extension is not installed. */
    fun binary(a: Analyzer, op: String, l: Bound, r: Bound): Bound? {
        if (!installed()) return null
        val ops = setOf("%", "<->", "<%", "%>", "<<->", "<->>", "<<%", "%>>", "<<<->", "<->>>")
        if (op !in ops) return null
        fun textual(b: Bound) = b.type === UnknownType || TypeSupport.isTextLike(b.type)
        if (!textual(l) || !textual(r)) return null
        val lt = a.coerce(l, Text); val rt = a.coerce(r, Text)
        fun f(x: Any?, y: Any?, c: EvalContext): Any = when (op) {
            "%" -> similarity(x as String, y as String) >= limit(c, "pg_trgm.similarity_threshold", 0.3f)
            "<->" -> 1f - similarity(x as String, y as String)
            "<%" -> wordSimilarity(x as String, y as String, false) >= limit(c, "pg_trgm.word_similarity_threshold", 0.6f)
            "%>" -> wordSimilarity(y as String, x as String, false) >= limit(c, "pg_trgm.word_similarity_threshold", 0.6f)
            "<<->" -> 1f - wordSimilarity(x as String, y as String, false)
            "<->>" -> 1f - wordSimilarity(y as String, x as String, false)
            "<<%" -> wordSimilarity(x as String, y as String, true) >= limit(c, "pg_trgm.strict_word_similarity_threshold", 0.5f)
            "%>>" -> wordSimilarity(y as String, x as String, true) >= limit(c, "pg_trgm.strict_word_similarity_threshold", 0.5f)
            "<<<->" -> 1f - wordSimilarity(x as String, y as String, true)
            else -> 1f - wordSimilarity(y as String, x as String, true)
        }
        val distance = op.contains("->")
        return BCall(if (distance) Float4 else Bool, listOf(lt, rt), true, op) { v, c -> f(v[0], v[1], c) }
    }
}
