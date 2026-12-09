// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.parser.nativelib

import com.sunbeamforce.lethe.sql.ParserBackend
import java.util.ServiceLoader

/** Platform smoke test: loads the bundled libpg_query of every major through the ServiceLoader-found backend and parses a statement, a syntax error and a PL/pgSQL function. Exit code 1 on any failure. */
fun main() {
    val b = ServiceLoader.load(ParserBackend::class.java).first { it.name == "native" }
    var ok = true
    for (major in listOf(16, 17)) {
        val tree = b.parse("select 1 as x", major); val err = b.parse("selec 1", major)
        val pl = b.parsePlpgsql("create function f() returns int language plpgsql as \$\$ begin return 1; end \$\$", major)
        val good = tree.json?.contains("SelectStmt") == true && err.error?.cursorPosition == 1 && pl.json?.contains("PLpgSQL_function") == true
        if (!good) println("  tree=${tree.json?.take(60)} err=${err.error?.message}@${err.error?.cursorPosition} pl=${pl.json?.take(60)} ${pl.error?.message}")
        println("SMOKE pg$major ${if (good) "ok" else "FAILED"} (${System.getProperty("os.name")} ${System.getProperty("os.arch")})"); ok = ok && good
    }
    if (!ok) System.exit(1)
}
