// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException

/** Reads a possibly qualified, possibly quoted name the way the `reg*` input functions do: unquoted parts fold to lower case, `"..."` keeps its case, `""` is a quote. */
internal object QualifiedNames {
    private fun invalid(text: String): Nothing = throw PgException("42602", "invalid name syntax")

    fun parse(text: String): List<String> {
        val parts = ArrayList<String>(); var i = 0; val n = text.length
        fun skipSpaces() { while (i < n && text[i].isWhitespace()) i++ }
        skipSpaces()
        if (i >= n) invalid(text)
        while (true) {
            skipSpaces()
            val sb = StringBuilder()
            if (i < n && text[i] == '"') {
                i++
                while (true) {
                    if (i >= n) invalid(text)
                    if (text[i] == '"') { if (i + 1 < n && text[i + 1] == '"') { sb.append('"'); i += 2 } else { i++; break } } else sb.append(text[i++])
                }
                if (sb.isEmpty()) invalid(text)
            } else {
                while (i < n && text[i] != '.' && !text[i].isWhitespace()) sb.append(text[i++].let { if (it.code < 128) it.lowercaseChar() else it })
                if (sb.isEmpty()) invalid(text)
            }
            parts += sb.toString()
            skipSpaces()
            if (i >= n) return parts
            if (text[i] == '.') { i++; continue }
            invalid(text)
        }
    }
}
