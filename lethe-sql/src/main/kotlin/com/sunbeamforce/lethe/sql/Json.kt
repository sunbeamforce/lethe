// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

/** Minimal JSON value model for libpg_query's parse trees. Immutable; objects keep insertion order. */
internal sealed interface Json {
    /** [sql] marks an object made from an SQL row: as `json` text it prints without spaces, as PostgreSQL does. */
    data class Obj(val fields: Map<String, Json>) : Json { var sql: Boolean = false; fun asSql(): Obj = apply { sql = true } }
    /** [sql] marks an array that came from an SQL array value: as `json` text it prints without spaces, as PostgreSQL does. */
    data class Arr(val elements: List<Json>) : Json { var sql: Boolean = false; fun asSql(): Arr = apply { sql = true } }
    data class Str(val value: String) : Json
    data class Num(val text: String) : Json {
        val long: Long get() = text.toLong()
        val int: Int get() = text.toInt()
        val double: Double get() = text.toDouble()
    }
    data class Bool(val value: Boolean) : Json
    data object Null : Json

    /** Field of an object, or null when absent or this is not an object. */
    operator fun get(key: String): Json? = (this as? Obj)?.fields?.get(key)

    /** Element of an array, or null when out of range or this is not an array. */
    operator fun get(index: Int): Json? = (this as? Arr)?.elements?.getOrNull(index)

    val str: String? get() = (this as? Str)?.value
    val items: List<Json> get() = (this as? Arr)?.elements ?: emptyList()
}

/** Hand-written recursive-descent JSON reader. Measured: 1-3 ms for the first call in a fresh JVM and about 3 microseconds per statement afterwards; Jackson's first ObjectMapper plus readTree costs 144-182 ms in a fresh JVM, so it is not used. */
internal object JsonReader {
    class JsonException(message: String) : RuntimeException(message)

    /** The text nests deeper than the stack depth the session allows (PostgreSQL: 54001 stack depth limit exceeded). */
    class JsonDepthException : RuntimeException("nesting too deep")

    /**
     * The deepest nesting a text may have; the engine sets it for the statement it runs from `max_stack_depth`, so the
     * answer does not depend on the size of the JVM's thread stacks.
     */
    val nestingLimit: ThreadLocal<Int> = ThreadLocal.withInitial { Int.MAX_VALUE }

    /** Does any object in [s] repeat a key? (`IS JSON WITH UNIQUE KEYS`); false when [s] is not JSON. */
    fun hasDuplicateKeys(s: String): Boolean {
        val p = Parser(s)
        return try { p.value(); p.skipWs(); p.i == s.length && p.dup } catch (e: JsonException) { false } catch (e: IndexOutOfBoundsException) { false }
    }

    fun parse(s: String): Json {
        val p = Parser(s)
        // running off the end of the text is an invalid-input error, never an index error (PostgreSQL: "The input string ended unexpectedly.")
        val v = try { p.value() } catch (e: IndexOutOfBoundsException) { throw JsonException("The input string ended unexpectedly.") }
        p.skipWs()
        if (p.i != s.length) throw JsonException("trailing content at ${p.i}")
        return v
    }

    private class Parser(val s: String) {
        var i = 0
        var dup = false
        private var depth = 0
        private val limit = nestingLimit.get()

        private inline fun <T> nested(body: () -> T): T {
            if (++depth > limit) throw JsonDepthException()
            try { return body() } finally { depth-- }
        }

        fun skipWs() { while (i < s.length && s[i].let { it == ' ' || it == '\n' || it == '\t' || it == '\r' }) i++ }

        fun value(): Json {
            skipWs()
            if (i >= s.length) throw JsonException("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> Json.Str(string())
                't' -> literal("true", Json.Bool(true))
                'f' -> literal("false", Json.Bool(false))
                'n' -> literal("null", Json.Null)
                else -> if (c == '-' || c in '0'..'9') number() else throw JsonException("unexpected '$c' at $i")
            }
        }

        fun literal(word: String, v: Json): Json {
            if (!s.startsWith(word, i)) throw JsonException("bad literal at $i")
            i += word.length; return v
        }

        fun number(): Json {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i] in '0'..'9' || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) i++
            return Json.Num(s.substring(start, i))
        }

        fun string(): String {
            i++ // opening quote
            var b: StringBuilder? = null
            var start = i
            while (true) {
                if (i >= s.length) throw JsonException("unterminated string")
                val c = s[i]
                if (c == '"') { val r = if (b == null) s.substring(start, i) else b.append(s, start, i).toString(); i++; return r }
                if (c == '\\') {
                    if (b == null) b = StringBuilder()
                    b.append(s, start, i); i++
                    when (val e = s[i]) {
                        '"', '\\', '/' -> b.append(e)
                        'b' -> b.append('\b'); 'f' -> b.append('\u000c'); 'n' -> b.append('\n'); 'r' -> b.append('\r'); 't' -> b.append('\t')
                        'u' -> {
                            val hex = if (i + 5 <= s.length) s.substring(i + 1, i + 5) else ""
                            b.append((hex.takeIf { h -> h.length == 4 && h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } } ?: throw JsonException("\"\\u\" must be followed by four hexadecimal digits.")).toInt(16).toChar()); i += 4
                        }
                        else -> throw JsonException("bad escape \\$e at $i")
                    }
                    i++; start = i
                } else i++
            }
        }

        fun arr(): Json = nested { arr0() }

        private fun arr0(): Json {
            i++; val items = ArrayList<Json>()
            skipWs()
            if (s[i] == ']') { i++; return Json.Arr(items) }
            while (true) {
                items += value(); skipWs()
                when (s[i]) { ',' -> i++; ']' -> { i++; return Json.Arr(items) }; else -> throw JsonException("expected , or ] at $i") }
            }
        }

        fun obj(): Json = nested { obj0() }

        private fun obj0(): Json {
            i++; val fields = LinkedHashMap<String, Json>()
            skipWs()
            if (s[i] == '}') { i++; return Json.Obj(fields) }
            while (true) {
                skipWs()
                if (s[i] != '"') throw JsonException("expected key at $i")
                val k = string(); skipWs()
                if (s[i] != ':') throw JsonException("expected : at $i")
                i++; if (fields.put(k, value()) != null) dup = true; skipWs()
                when (s[i]) { ',' -> i++; '}' -> { i++; return Json.Obj(fields) }; else -> throw JsonException("expected , or } at $i") }
            }
        }
    }
}
