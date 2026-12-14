// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

/**
 * The Snowball "English" stemmer (Porter2), implemented from the algorithm's published description: vowel and region definitions, the exceptional forms, and steps 0 to 5.
 * [stem] takes a lower-case word.
 */
internal object EnglishStemmer {
    private fun isVowel(c: Char) = c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y'
    private val doubles = listOf("bb", "dd", "ff", "gg", "mm", "nn", "pp", "rr", "tt")
    private val validLi = "cdeghkmnrt"

    private val exceptions = mapOf("skis" to "ski", "skies" to "sky", "dying" to "die", "lying" to "lie", "tying" to "tie", "idly" to "idl", "gently" to "gentl", "ugly" to "ugli", "early" to "earli", "only" to "onli", "singly" to "singl",
        "sky" to "sky", "news" to "news", "howe" to "howe", "atlas" to "atlas", "cosmos" to "cosmos", "bias" to "bias", "andes" to "andes")
    private val afterStep1a = setOf("inning", "outing", "canning", "herring", "earring", "proceed", "exceed", "succeed")

    /** The index where the region after the first non-vowel that follows a vowel begins, starting the search at [from]. */
    private fun regionStart(w: CharArray, len: Int, from: Int): Int {
        var i = from
        while (i < len && !isVowel(w[i])) i++
        while (i < len && isVowel(w[i])) i++
        return if (i < len) i + 1 else len
    }

    fun stem(word0: String): String {
        exceptions[word0]?.let { return it }
        if (word0.length <= 2) return word0
        var s = word0
        if (s.startsWith("'")) s = s.substring(1)
        if (s.length <= 2) return s
        val sb = StringBuilder(s)
        if (sb[0] == 'y') sb.setCharAt(0, 'Y')
        for (i in 1 until sb.length) if (sb[i] == 'y' && isVowel(sb[i - 1]) && sb[i - 1] != 'Y') sb.setCharAt(i, 'Y')

        fun r1(): Int {
            val w = sb.toString().toCharArray()
            val start = when { sb.startsWith("gener") -> 5; sb.startsWith("commun") -> 6; sb.startsWith("arsen") -> 5
                // PostgreSQL 19's Snowball treats two more prefixes this way (organ-, inter-): organic and organal are kept, organization is organiz, interfering is interfer
                PostgresVersion.default.major >= 19 && (sb.startsWith("organ") || sb.startsWith("inter")) -> 5
                PostgresVersion.default.major >= 19 && sb.startsWith("univers") -> 7
                else -> -1 }
            return if (start >= 0) start else regionStart(w, w.size, 0)
        }
        fun r2(r1: Int): Int = regionStart(sb.toString().toCharArray(), sb.length, r1)
        var R1 = r1(); var R2 = r2(R1)
        fun ends(suffix: String) = sb.endsWith(suffix)
        fun longest(vararg sufs: String): String? = sufs.filter { ends(it) }.maxByOrNull { it.length }
        fun cut(n: Int) { sb.setLength(sb.length - n) }
        fun replace(suffix: String, with: String) { cut(suffix.length); sb.append(with) }
        fun hasVowel(upTo: Int): Boolean { for (i in 0 until upTo) if (isVowel(sb[i])) return true; return false }
        fun shortSyllableEnd(len: Int): Boolean {
            if (len == 2) return isVowel(sb[0]) && !isVowel(sb[1])
            if (len < 3) return false
            val a = sb[len - 3]; val b = sb[len - 2]; val c = sb[len - 1]
            return !isVowel(a) && isVowel(b) && !isVowel(c) && c != 'w' && c != 'x' && c != 'Y'
        }
        fun isShort(): Boolean = R1 >= sb.length && shortSyllableEnd(sb.length)

        // step 0
        longest("'s'", "'s", "'")?.let { cut(it.length) }
        // step 1a
        when (longest("sses", "ied", "ies", "us", "ss", "s")) {
            "sses" -> replace("sses", "ss")
            "ied", "ies" -> { val suf = if (ends("ied")) "ied" else "ies"; if (sb.length - suf.length > 1) replace(suf, "i") else replace(suf, "ie") }
            "s" -> if (hasVowel(sb.length - 2)) cut(1)
        }
        if (sb.toString() in afterStep1a) return sb.toString().replace('Y', 'y')
        // step 1b
        when (longest("eedly", "eed", "ingly", "edly", "ing", "ed")) {
            "eedly" -> if (sb.length - 5 >= R1) replace("eedly", "ee")
            "eed" -> if (sb.length - 3 >= R1) replace("eed", "ee")
            null -> {}
            else -> {
                val suf = longest("ingly", "edly", "ing", "ed")!!
                if (hasVowel(sb.length - suf.length)) {
                    cut(suf.length)
                    if (ends("at") || ends("bl") || ends("iz")) sb.append('e')
                    // PostgreSQL 18's Snowball keeps the double letter of a three letter stem that starts with a, e or o (add, ebb, egg, err, odd, app): observed against 18.7
                    else if (doubles.any { ends(it) }) { if (!(PostgresVersion.default.major >= 18 && sb.length == 3 && sb[0] in "aeo")) cut(1) }
                    else if (isShort()) sb.append('e')
                }
            }
        }
        // step 1c
        if (sb.length > 2 && (sb.last() == 'y' || sb.last() == 'Y') && !isVowel(sb[sb.length - 2])) sb.setCharAt(sb.length - 1, 'i')
        // step 2
        longest("ization", "ational", "fulness", "ousness", "iveness", "tional", "biliti", "lessli", "entli", "ation", "alism", "aliti", "ousli", "iviti", "fulli", "enci", "anci", "abli", "izer", "ator", "alli", "bli", "ogi", "li", *(if (PostgresVersion.default.major >= 19) arrayOf("ogist") else emptyArray()))?.let { suf ->
            if (sb.length - suf.length >= R1) when (suf) {
                "tional" -> replace(suf, "tion"); "enci" -> replace(suf, "ence"); "anci" -> replace(suf, "ance"); "abli" -> replace(suf, "able"); "entli" -> replace(suf, "ent")
                "izer", "ization" -> replace(suf, "ize"); "ational", "ation", "ator" -> replace(suf, "ate"); "alism", "aliti", "alli" -> replace(suf, "al")
                "fulness" -> replace(suf, "ful"); "ousli", "ousness" -> replace(suf, "ous"); "iveness", "iviti" -> replace(suf, "ive"); "biliti", "bli" -> replace(suf, "ble")
                "ogi" -> if (sb.length >= 4 && sb[sb.length - 4] == 'l') replace(suf, "og"); "ogist" -> if (sb.length >= 6 && sb[sb.length - 6] == 'l') replace(suf, "og");          // 19: biologist is biolog
                 "fulli" -> replace(suf, "ful"); "lessli" -> replace(suf, "less")
                "li" -> if (sb.length >= 3 && validLi.indexOf(sb[sb.length - 3]) >= 0) cut(2)
            }
        }
        // step 3
        longest("ational", "tional", "alize", "icate", "iciti", "ative", "ical", "ness", "ful")?.let { suf ->
            if (sb.length - suf.length >= R1) when (suf) {
                "tional" -> replace(suf, "tion"); "ational" -> replace(suf, "ate"); "alize" -> replace(suf, "al"); "icate", "iciti", "ical" -> replace(suf, "ic")
                "ful", "ness" -> cut(suf.length); "ative" -> if (sb.length - suf.length >= R2) cut(suf.length)
            }
        }
        // step 4
        longest("ement", "ance", "ence", "able", "ible", "ment", "ant", "ent", "ion", "ism", "ate", "iti", "ous", "ive", "ize", "al", "er", "ic")?.let { suf ->
            if (sb.length - suf.length >= R2) {
                if (suf == "ion") { if (sb.length >= 4 && (sb[sb.length - 4] == 's' || sb[sb.length - 4] == 't')) cut(3) } else cut(suf.length)
            }
        }
        // step 5
        if (sb.isNotEmpty() && sb.last() == 'e') { if (sb.length - 1 >= R2 || (sb.length - 1 >= R1 && !shortSyllableEnd(sb.length - 1))) cut(1) }
        else if (sb.isNotEmpty() && sb.last() == 'l' && sb.length - 1 >= R2 && sb.length >= 2 && sb[sb.length - 2] == 'l') cut(1)
        return sb.toString().replace('Y', 'y')
    }
}
