// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** `ts_headline`: the part of a document around the best match of a query, with the matching words marked. */
internal object TextHeadline {
    private class Word(val start: Int, val end: Int, val lexeme: String?, val countsAsWord: Boolean, var hit: Boolean = false)

    private fun options(text: String?): Map<String, String> {
        val out = HashMap<String, String>()
        if (text == null) return out
        for (part in text.split(',')) {
            val i = part.indexOf('='); if (i < 0) { if (part.isBlank()) continue; throw PgException("22023", "invalid text search headline option: \"${part.trim()}\"") }
            out[part.substring(0, i).trim().lowercase()] = part.substring(i + 1).trim().removeSurrounding("\"")
        }
        return out
    }

    private fun int(o: Map<String, String>, key: String, default: Int, min: Int): Int {
        val v = o[key] ?: return default
        val n = v.toIntOrNull() ?: throw PgException("22023", "could not parse headline option \"$key\": \"$v\"")
        if (n < min) throw PgException("22023", "$key must be ${if (min == 0) "a non-negative" else "greater than $min"} value".replace("greater than 0 value", "greater than zero"))
        return n
    }

    fun headline(config: String, text: String, query: TsQueryValue, opt: String?): String {
        val o = options(opt)
        val known = setOf("startsel", "stopsel", "maxwords", "minwords", "shortword", "highlightall", "maxfragments", "fragmentdelimiter")
        for (k in o.keys) if (k !in known) throw PgException("22023", "unrecognized headline parameter: \"$k\"")
        val startSel = o["startsel"] ?: "<b>"; val stopSel = o["stopsel"] ?: "</b>"
        val maxWords = int(o, "maxwords", 35, 1); val minWords = int(o, "minwords", 15, 1)
        if (minWords >= maxWords) throw PgException("22023", "MinWords should be less than MaxWords")
        if (int(o, "maxfragments", 0, 0) > 0) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "ts_headline with MaxFragments is not supported yet")
        val highlightAll = o["highlightall"]?.lowercase() in setOf("true", "t", "on", "1", "yes", "y")
        val toks = TextSearch.tokens(text)
        // place every token in the original text: hosts and paths of a URL share its start, hyphenated parts lie inside their compound
        val words = ArrayList<Word>(); var cursor = 0; var urlStart = -1; var urlHostEnd = -1; var compoundStart = -1
        for (t in toks) {
            val from = when (t.type) { "host" -> urlStart; "url_path" -> urlHostEnd; "hword_asciipart", "hword_part", "hword_numpart" -> compoundStart; else -> cursor }
            val s = text.indexOf(t.text, maxOf(from, 0)).let { if (it < 0) text.lowercase().indexOf(t.text.lowercase(), maxOf(from, 0)) else it }
            if (s < 0) continue
            val e = s + t.text.length
            when (t.type) { "url" -> { urlStart = s; urlHostEnd = -1 }; "host" -> urlHostEnd = e; "asciihword", "hword", "numhword" -> compoundStart = s }
            if (t.type !in setOf("host", "url_path", "hword_asciipart", "hword_part", "hword_numpart")) cursor = e
            if (t.type in setOf("host", "url_path", "hword_asciipart", "hword_part", "hword_numpart", "protocol")) continue
            val lex = TextSearch.lexeme(config, t)
            words += Word(s, e, lex?.takeIf { it.isNotEmpty() }, lex != null)
        }
        val items = TextSearch.operands(query.root)
        for (w in words) w.hit = w.lexeme != null && items.any { it.text == w.lexeme || (it.prefix && w.lexeme.startsWith(it.text)) }
        if (words.isEmpty()) return text
        fun render(from: Int, to: Int): String {
            val sb = StringBuilder(); var pos = words[from].start
            for (k in from..to) { val w = words[k]; sb.append(text, pos, w.start); if (w.hit) sb.append(startSel).append(text, w.start, w.end).append(stopSel) else sb.append(text, w.start, w.end); pos = w.end }
            return sb.toString()
        }
        if (highlightAll) return text.substring(0, words[0].start) + render(0, words.size - 1) + text.substring(words.last().end)
        // covers: minimal runs of words that satisfy the query; the one matching the most words wins
        fun satisfied(a: Int, b: Int): Boolean {
            val v = TsVector.build((a..b).filter { words[it].hit }.map { TsLexeme(words[it].lexeme!!, listOf(TsPos(it + 1))) })
            return TextSearch.matches(v, query)
        }
        var best: IntArray? = null; var bestHits = -1
        if (query.root != null && words.any { it.hit }) {
            var start = 0
            while (start < words.size) {
                if (!words[start].hit) { start++; continue }
                var end = start
                while (end < words.size && !satisfied(start, end)) end++
                if (end >= words.size) break
                var begin = end; while (begin > start && !satisfied(begin, end)) begin--
                val hits = (begin..end).count { words[it].hit }
                if (hits > bestHits) { bestHits = hits; best = intArrayOf(begin, end) }
                start = begin + 1
            }
        }
        val shortWord = int(o, "shortword", 3, 0)
        fun counted(w: Word) = w.hit || (w.end - w.start) > shortWord
        var from: Int; var to: Int
        var leading = false; var trailing = false
        val last = words.size - 1
        if (best == null) {
            from = 0; to = minOf(last, minWords - 1)          // nothing matched: the first MinWords words
        } else {
            from = best[0]; to = best[1]
            if (to - from + 1 > maxWords) {
                to = from + maxWords - 1
                while (to > from && !words[to].hit && (words[to].end - words[to].start) <= shortWord) to--          // a cut-off headline does not end on a short word
            } else {
                var n = (from..to).count { counted(words[it]) }; var raw = to - from + 1
                while (n < minWords && raw < maxWords) { if (to < last) { to++; raw++; if (counted(words[to])) n++ } else { trailing = true; break } }
                if (n < minWords) { while (n < minWords && raw < maxWords && from > 0) { from--; raw++; if (counted(words[from])) n++ }; if (from == 0) leading = true }
            }
        }
        val body = render(from, to)
        return (if (leading) text.substring(0, words[0].start) else "") + body + (if (trailing) text.substring(words[last].end) else "")
    }
}
