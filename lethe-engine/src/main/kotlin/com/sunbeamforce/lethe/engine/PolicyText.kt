// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr

/**
 * The text pg_policies shows for a policy's expressions: the server prints the analysed expression, with types made visible (`'x'::text`, `= ANY (ARRAY[...])`, `CURRENT_USER`). This prints the bound form for the
 * node kinds it knows; for anything else it falls back to the source text, which differs from the server's (listed in the compatibility notes).
 */
internal object PolicyText {
    fun of(b: Bound, source: Expr): String = bound(b) ?: Deparse.expr(source)

    private val infix = setOf("=", "<>", "<", ">", "<=", ">=", "+", "-", "*", "/", "%", "||", "&", "|", "#", "<<", ">>")
    private val keywords = mapOf("current_user" to "CURRENT_USER", "session_user" to "SESSION_USER", "user" to "USER", "current_role" to "CURRENT_ROLE", "current_date" to "CURRENT_DATE", "current_schema" to "CURRENT_SCHEMA",
        "localtimestamp" to "LOCALTIMESTAMP", "current_timestamp" to "CURRENT_TIMESTAMP", "current_time" to "CURRENT_TIME", "localtime" to "LOCALTIME", "current_catalog" to "CURRENT_CATALOG")

    private fun all(list: List<Bound>): List<String>? { val out = ArrayList<String>(); for (x in list) out += bound(x) ?: return null; return out }

    private fun bound(b: Bound): String? = when (b) {
        is BColumn -> b.label
        is BConst -> const(b)
        is BAnd -> all(b.args)?.joinToString(" AND ")?.let { "($it)" }
        is BOr -> all(b.args)?.joinToString(" OR ")?.let { "($it)" }
        is BNot -> bound(b.arg)?.let { "(NOT $it)" }
        is BIsNull -> bound(b.arg)?.let { "($it IS ${if (b.negated) "NOT " else ""}NULL)" }
        is BCoalesce -> all(b.args)?.joinToString(", ")?.let { "COALESCE($it)" }
        is BIn -> bound(b.arg)?.let { a -> all(b.values)?.joinToString(", ")?.let { v -> if (b.negated) "($a <> ALL (ARRAY[$v]))" else "($a = ANY (ARRAY[$v]))" } }
        is BCast -> (b.arg as? BCall)?.takeIf { it.args.isEmpty() && it.name in keywords }?.let { keywords[it.name] } ?: bound(b.arg)?.let { "($it)::${TypeSupport.display(b.type)}" }          // the server compares text with the keyword functions without a cast
        is BCall -> call(b)
        else -> null
    }

    private fun call(b: BCall): String? {
        keywords[b.name]?.let { if (b.args.isEmpty()) return it }
        val args = all(b.args) ?: return null
        return if (b.name in infix && args.size == 2) "(${args[0]} ${b.name} ${args[1]})" else if (b.name == "!=" && args.size == 2) "(${args[0]} <> ${args[1]})" else "${b.name}(${args.joinToString(", ")})"
    }

    private fun const(b: BConst): String? {
        val v = b.value ?: return null
        return when {
            b.type === Bool -> v.toString()
            v is Int || v is Long || v is Short -> v.toString()
            b.type === Text && v is String -> "'" + v.replace("'", "''") + "'::text"
            else -> null
        }
    }
}
