// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr

/** Text PostgreSQL writes for definitions: `pg_get_functiondef` and its helpers. */
internal object Definitions {
    fun ident(s: String): String = Library.quoteIdent(s)
    private fun typeName(t: PgType): String = TypeSupport.display(t)

    /** A constant default as `pg_get_expr` writes it, or null when it is not one this knows how to write. */
    private fun constant(e: Expr, type: PgType): String? = when (e) {
        is Expr.Const -> when (e.kind) {
            Expr.Const.Kind.NULL -> "NULL::${typeName(type)}"
            Expr.Const.Kind.STRING -> "'" + (e.text ?: "").replace("'", "''") + "'::${typeName(type)}"
            Expr.Const.Kind.BOOLEAN -> e.text ?: "false"
            Expr.Const.Kind.INTEGER, Expr.Const.Kind.NUMERIC -> if (type === Int4 || type is NumericType || type === Int8 || type === Float8) e.text else e.text + "::" + typeName(type)
            else -> null
        }
        is Expr.Cast -> null
        else -> null
    }

    /** `name type [DEFAULT expr]` of every parameter (with modes), the way `pg_get_function_arguments` prints them. */
    fun arguments(fn: UserFunction, identityOnly: Boolean = false): String = fn.params.filter { it.mode != "TABLE" && (!identityOnly || it.mode != "OUT") }.joinToString(", ") { p ->
        val sb = StringBuilder()
        when (p.mode) { "OUT" -> sb.append("OUT "); "INOUT" -> sb.append("INOUT "); "VARIADIC" -> sb.append("VARIADIC "); "IN" -> if (fn.procedure && !identityOnly) sb.append("IN ") }          // a procedure's IN is written out
        if (p.name != null && !identityOnly) sb.append(ident(p.name)).append(' ')
        else if (p.name != null && identityOnly) sb.append(ident(p.name)).append(' ')
        sb.append(typeName(p.type))
        if (p.default != null && !identityOnly) sb.append(" DEFAULT ").append(if (p.default is Expr.Const && p.default.kind == Expr.Const.Kind.NULL) "NULL::" + typeName(p.type) else Deparse.expr(p.default, p.type))
        sb.toString()
    }

    fun result(fn: UserFunction): String = when (fn.returnKind) {
        ReturnKind.VOID -> "void"
        ReturnKind.TRIGGER -> "trigger"
        ReturnKind.SCALAR -> typeName(fn.returnType!!)
        ReturnKind.SET_SCALAR -> "SETOF " + typeName(fn.returnType!!)
        ReturnKind.SET_ROWS -> if (fn.params.any { it.mode == "TABLE" }) "TABLE(" + fn.columns.joinToString(", ") { (n, t) -> ident(n) + " " + typeName(t) } + ")" else "SETOF record"
    }

    private fun quoteLiteral(s: String) = "'" + s.replace("'", "''") + "'"

    fun functionDef(fn: UserFunction): String {
        val sb = StringBuilder()
        sb.append("CREATE OR REPLACE ").append(if (fn.procedure) "PROCEDURE " else "FUNCTION ").append(ident(fn.schema)).append('.').append(ident(fn.name)).append('(').append(arguments(fn.also { })).append(")\n")
        if (!fn.procedure) sb.append(" RETURNS ").append(result(fn)).append('\n')
        sb.append(" LANGUAGE ").append(fn.language).append('\n')
        val options = StringBuilder()          // the volatility, STRICT and SECURITY DEFINER share one line
        when (fn.volatility.lowercase()) { "immutable" -> options.append(" IMMUTABLE"); "stable" -> options.append(" STABLE") }
        if (fn.strict) options.append(" STRICT")
        if (fn.securityDefiner) options.append(" SECURITY DEFINER")
        if (options.isNotEmpty()) sb.append(options).append('\n')
        for ((n, v) in fn.config) sb.append(" SET ").append(ident(n)).append(" TO ").append(quoteLiteral(v)).append('\n')
        var tag = if (fn.procedure) "procedure" else "function"; while (fn.body.contains("$$tag$")) tag += "_"
        sb.append("AS \$$tag\$").append(fn.body).append("\$$tag\$\n")
        return sb.toString()
    }
}
