// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import java.util.ServiceLoader

/** A syntax error reported by the PostgreSQL parser: Postgres's own message and cursor position (1-based character offset). */
public class ParserError(
    public val message: String,
    public val cursorPosition: Int,
    public val line: Int,
    public val context: String?,
    public val function: String?,
    public val file: String?,
)

/** The outcome of one parse call: exactly one of [json] (the libpg_query JSON text) and [error] is set. */
public class ParserResult private constructor(public val json: String?, public val error: ParserError?) {
    public companion object {
        public fun ok(json: String): ParserResult = ParserResult(json, null)
        public fun failure(error: ParserError): ParserResult = ParserResult(null, error)
    }
}

/** A resource problem inside a parser backend (not a syntax error): the caller turns it into a SQLSTATE error and the backend stays usable. */
public class ParserResourceException(public val kind: Kind, message: String, cause: Throwable? = null) : RuntimeException(message, cause) {
    public enum class Kind { INTERRUPTED, OUT_OF_RESOURCES, STACK_DEPTH }
}

/**
 * The real PostgreSQL parser (libpg_query) behind one interface, so Lethe can run it as WebAssembly (default, no native code) or as a native library
 * (optional module `lethe-parser-native`). Both return libpg_query's JSON texts. Implementations must be thread-safe.
 */
public interface ParserBackend {
    /** `wasm` or `native`: the value of `-Dlethe.parser`. */
    public val name: String

    /** Parses one or more statements of PostgreSQL [major]. */
    public fun parse(sql: String, major: Int): ParserResult

    /** Parses a `CREATE FUNCTION ... LANGUAGE plpgsql` or `DO` statement and returns the PL/pgSQL tree. */
    public fun parsePlpgsql(sql: String, major: Int): ParserResult
}

/** Chooses the backend from `-Dlethe.parser` (default `wasm`). There is no silent fallback: an unavailable choice is an error that names the choice. */
internal object ParserBackends {
    internal const val PROPERTY: String = "lethe.parser"

    /** The chosen backend behind a bounded parse cache unless `-Dlethe.parser.cache=false`. */
    val selected: ParserBackend by lazy { select(System.getProperty(PROPERTY)).let { if (System.getProperty("lethe.parser.cache") == "false") it else CachingParser(it) } }

    internal fun select(choice: String?): ParserBackend = when (val name = choice?.trim()?.lowercase()?.ifEmpty { null } ?: "wasm") {
        "wasm" -> WasmParser
        "native" -> ServiceLoader.load(ParserBackend::class.java).firstOrNull { it.name == "native" }
            ?: throw IllegalStateException("-D$PROPERTY=native needs the module com.sunbeamforce:lethe-parser-native on the classpath (and, on JDK 24 and later, --enable-native-access=ALL-UNNAMED). Remove the property to use the WebAssembly parser.")
        else -> throw IllegalArgumentException("-D$PROPERTY=$name is not known; use wasm (default) or native.")
    }
}

/**
 * Parsing is a pure function of (major, text), and test suites repeat statements (Hibernate sent 135,000 statements of which 10,800 were distinct), so results
 * are cached: at most [MAX_ENTRIES] entries and [MAX_CHARS] characters of result text in total, least recently used out first; texts over [MAX_TEXT] characters are not cached.
 * Resource failures are never cached.
 */
internal class CachingParser(private val delegate: ParserBackend) : ParserBackend {
    override val name: String get() = delegate.name
    private class Key(val major: Int, val plpgsql: Boolean, val sql: String) {
        private val hash = (sql.hashCode() * 31 + major) * 2 + (if (plpgsql) 1 else 0)
        override fun hashCode() = hash
        override fun equals(other: Any?) = other is Key && other.hash == hash && other.major == major && other.plpgsql == plpgsql && other.sql == sql
    }
    private val map = object : LinkedHashMap<Key, ParserResult>(256, 0.75f, true) {}
    private var chars = 0L

    private fun cost(k: Key, r: ParserResult) = (k.sql.length + (r.json?.length ?: 200)).toLong()

    private fun lookup(sql: String, major: Int, plpgsql: Boolean, compute: () -> ParserResult): ParserResult {
        if (sql.length > MAX_TEXT) return compute()
        val key = Key(major, plpgsql, sql)
        synchronized(map) { map[key] }?.let { return it }
        val r = compute()
        synchronized(map) {
            if (map.put(key, r) == null) chars += cost(key, r)
            val it = map.entries.iterator()
            while ((map.size > MAX_ENTRIES || chars > MAX_CHARS) && it.hasNext()) { val e = it.next(); chars -= cost(e.key, e.value); it.remove() }
        }
        return r
    }

    override fun parse(sql: String, major: Int): ParserResult = lookup(sql, major, false) { delegate.parse(sql, major) }
    override fun parsePlpgsql(sql: String, major: Int): ParserResult = lookup(sql, major, true) { delegate.parsePlpgsql(sql, major) }

    private companion object { const val MAX_ENTRIES = 8192; const val MAX_CHARS = 16_000_000L; const val MAX_TEXT = 20_000 }
}
