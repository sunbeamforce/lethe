// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.parser.nativelib

import com.sun.jna.Pointer
import com.sunbeamforce.lethe.sql.ParserBackend
import com.sunbeamforce.lethe.sql.ParserError
import com.sunbeamforce.lethe.sql.ParserResult

/** The optional native backend (`-Dlethe.parser=native`): libpg_query through JNA. Found by `ServiceLoader`. */
public class NativeParser : ParserBackend {
    override val name: String = "native"
    private fun str(p: Pointer?): String? = p?.getString(0, "UTF-8")
    private fun utf8z(s: String): ByteArray { val b = s.toByteArray(Charsets.UTF_8); return b.copyOf(b.size + 1) }
    private fun failure(err: Pointer): ParserResult { val e = ErrorStruct(err); return ParserResult.failure(ParserError(str(e.message) ?: "", e.cursorpos, e.lineno, str(e.context), str(e.funcname), str(e.filename))) }

    override fun parse(sql: String, major: Int): ParserResult {
        val lib = PgQueryNative.forMajor(major); val r = lib.pg_query_parse(utf8z(sql))
        try { r.error?.let { return failure(it) }; return ParserResult.ok(str(r.parse_tree)!!) } finally { lib.pg_query_free_parse_result(r) }
    }

    override fun parsePlpgsql(sql: String, major: Int): ParserResult {
        val lib = PgQueryNative.forMajor(major); val r = lib.pg_query_parse_plpgsql(utf8z(sql))
        try { r.error?.let { return failure(it) }; return ParserResult.ok(str(r.plpgsql_funcs)!!) } finally { lib.pg_query_free_plpgsql_parse_result(r) }
    }
}
