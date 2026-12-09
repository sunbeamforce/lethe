// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.parser.nativelib

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure

/** `PgQueryParseResult { char* parse_tree; char* stderr_buffer; PgQueryError* error; }` returned by value (libpg_query 16-5.2.0). */
@Structure.FieldOrder("parse_tree", "stderr_buffer", "error")
internal open class JsonResult : Structure() {
    @JvmField var parse_tree: Pointer? = null
    @JvmField var stderr_buffer: Pointer? = null
    @JvmField var error: Pointer? = null

    class ByValue : JsonResult(), Structure.ByValue
}

/** `PgQueryPlpgsqlParseResult { char* plpgsql_funcs; PgQueryError* error; }` returned by value. */
@Structure.FieldOrder("plpgsql_funcs", "error")
internal open class PlpgsqlResult : Structure() {
    @JvmField var plpgsql_funcs: Pointer? = null
    @JvmField var error: Pointer? = null

    class ByValue : PlpgsqlResult(), Structure.ByValue
}

/** `PgQueryError { char* message; char* funcname; char* filename; int lineno; int cursorpos; char* context; }` read through a pointer. */
@Structure.FieldOrder("message", "funcname", "filename", "lineno", "cursorpos", "context")
internal open class ErrorStruct : Structure {
    @JvmField var message: Pointer? = null
    @JvmField var funcname: Pointer? = null
    @JvmField var filename: Pointer? = null
    @JvmField var lineno: Int = 0
    @JvmField var cursorpos: Int = 0
    @JvmField var context: Pointer? = null

    constructor() : super()
    constructor(p: Pointer) : super(p) { read() }
}

internal interface PgQueryNative : Library {
    fun pg_query_parse(input: ByteArray): JsonResult.ByValue
    fun pg_query_free_parse_result(result: JsonResult.ByValue)
    fun pg_query_parse_plpgsql(input: ByteArray): PlpgsqlResult.ByValue
    fun pg_query_free_plpgsql_parse_result(result: PlpgsqlResult.ByValue)

    companion object {
        private val loaded = java.util.concurrent.ConcurrentHashMap<Int, PgQueryNative>()

        /** The parser library of PostgreSQL [major]: unpacked from the bundled `pg<major>/<platform>/libpg_query.*` resource (see tools/build-native.sh) and loaded by its full path, so several majors can coexist in one JVM. */
        fun forMajor(major: Int): PgQueryNative = loaded.computeIfAbsent(major) {
            val file = NativeLibraries.parserLibrary(major) ?: throw IllegalStateException("The PostgreSQL $major parser library (libpg_query) is not available for platform ${com.sun.jna.Platform.RESOURCE_PREFIX}. Build it with tools/build-native.sh (LIBPG_QUERY_TAG for another major).")
            try { Native.load(file.absolutePath, PgQueryNative::class.java) }
            catch (e: UnsatisfiedLinkError) {
                // a cache directory on a noexec mount refuses to load code: retry from a private temporary copy before giving up
                runCatching { Native.load(NativeLibraries.privateCopy(file).absolutePath, PgQueryNative::class.java) }.getOrNull()?.let { return@computeIfAbsent it }
                throw IllegalStateException("The PostgreSQL $major parser library could not be loaded from ${file.absolutePath}: ${e.message}", e)
            }
        }
    }
}

