// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

/** A syntax error from the PostgreSQL 16 parser, with Postgres's own message and cursor position (1-based character offset). */
internal data class ParseFailure(
    val message: String,
    val cursorPosition: Int,
    val line: Int,
    val context: String?,
    val function: String?,
    val file: String?,
)

internal sealed interface ParseOutcome<out T> {
    data class Ok<T>(val value: T) : ParseOutcome<T>
    data class Failure(val failure: ParseFailure) : ParseOutcome<Nothing>
}

/**
 * The real PostgreSQL 16 parser (libpg_query 16-5.2.0) through JNA (ADR 0006, ADR 0014: JSON parse tree). Thread-safe:
 * libpg_query keeps parser state in per-call memory contexts; verified by the 16-thread test in this module.
 */
internal object PgQuery {
    /** The PostgreSQL major version parsed when a caller names none. */
    const val DEFAULT_MAJOR: Int = 16

    private fun outcome(r: ParserResult): ParseOutcome<String> =
        r.error?.let { ParseOutcome.Failure(ParseFailure(it.message, it.cursorPosition, it.line, it.context, it.function, it.file)) } ?: ParseOutcome.Ok(r.json!!)

    /** Parses [sql] (one or more statements) and returns libpg_query's JSON parse tree text. */
    fun parseJson(sql: String, major: Int = DEFAULT_MAJOR): ParseOutcome<String> = outcome(ParserBackends.selected.parse(sql, major))

    /** Parses a `CREATE FUNCTION ... LANGUAGE plpgsql` statement and returns the PL/pgSQL parse tree (functions with their variables and statement tree) as JSON text. */
    fun parsePlpgsqlJson(createFunction: String, major: Int = DEFAULT_MAJOR): ParseOutcome<String> = outcome(ParserBackends.selected.parsePlpgsql(createFunction, major))

    /** [parsePlpgsqlJson] as a [Json] value: an array with one `{"PLpgSQL_function": {...}}` per function. */
    fun parsePlpgsql(createFunction: String, major: Int = DEFAULT_MAJOR): ParseOutcome<Json> = when (val r = parsePlpgsqlJson(createFunction, major)) {
        is ParseOutcome.Ok -> ParseOutcome.Ok(JsonReader.parse(r.value))
        is ParseOutcome.Failure -> r
    }

    /** Parses [sql] and returns the parse tree as a [Json] value: `{"version":..., "stmts":[{"stmt":{"SelectStmt":{...}}, ...}]}`. */
    fun parse(sql: String, major: Int = DEFAULT_MAJOR): ParseOutcome<Json> = when (val r = parseJson(sql, major)) {
        is ParseOutcome.Ok -> ParseOutcome.Ok(JsonReader.parse(r.value))
        is ParseOutcome.Failure -> r
    }
}
