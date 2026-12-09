// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.io.File

/** The English stemmer and stop-word list, word by word, against PostgreSQL 16: a sample of the system word list (every 7th word, lower-cased and capitalised). */
@EnabledIf("hasWords")
class StemmerDifferentialTest {
    companion object { private val file = File("/usr/share/dict/words"); @JvmStatic fun hasWords() = file.exists() }

    @Test fun englishStemsLikePostgres() {
        val words = file.readLines().filterIndexed { i, _ -> i % 7 == 0 }.filter { it.isNotBlank() }
        val extra = listOf("running", "ran", "happiness", "ponies", "cries", "ties", "skies", "dying", "lying", "inning", "proceed", "exceed", "agreed", "feed", "bleed", "hopping", "hoped", "fizzed", "generously", "communism", "arsenal", "knightly", "ugly", "early", "only", "singly", "news", "sky", "atlas", "cosmos", "bias", "andes", "howe",
            "the", "and", "of", "to", "a", "in", "is", "it", "you", "that", "he", "was", "for", "on", "are", "with", "as", "i", "his", "they", "be", "at", "one", "have", "this", "from", "or", "had", "by", "not", "but", "what", "all", "were", "we", "when", "your", "can", "said", "there", "use", "an", "each", "which", "she", "do", "how", "their", "if", "will", "up", "other", "about", "out", "many", "then", "them", "these", "so", "some", "her", "would", "make", "like", "him", "into", "time", "has", "look", "two", "more", "write", "go", "see", "number", "no", "way", "could", "people", "my", "than", "first", "water", "been", "call", "who", "oil", "its", "now", "find", "long", "down", "day", "did", "get", "come", "made", "may", "part", "myself", "yourselves", "doing", "because", "until", "while", "against", "between", "during", "above", "below", "off", "over", "under", "again", "further", "once", "here", "why", "both", "few", "most", "such", "nor", "own", "same", "too", "very", "s", "t", "just", "don", "should")
        val all = (words + extra).distinct()
        val results = listOf(System.getProperty("lethe.oracle", "zonky-c"), "lethe").map { id ->
            val cand = Candidates.byId(id).also { it.start() }
            val db = cand.createDatabase()
            try {
                db.connect().use { c ->
                    val out = LinkedHashMap<String, String>()
                    for (chunk in all.chunked(1000)) {
                        c.prepareStatement("select w, to_tsvector('english', w)::text from unnest(?::text[]) w").use { ps ->
                            ps.setArray(1, c.createArrayOf("text", chunk.toTypedArray()))
                            ps.executeQuery().use { rs -> while (rs.next()) out[rs.getString(1)] = rs.getString(2) }
                        }
                    }
                    out
                }
            } finally { runCatching { db.close() } }
        }
        val diffs = all.filter { results[0][it] != results[1][it] }
        println("LETHESTEM ${diffs.size} of ${all.size} words differ")
        diffs.take(40).forEach { println("LETHESTEM $it: oracle=${results[0][it]} lethe=${results[1][it]}") }
        assertEquals(0, diffs.size)
    }
}
