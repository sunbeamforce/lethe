// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr

/** Text PostgreSQL writes for definitions: `pg_get_functiondef` and its helpers. */
internal object Definitions {
    /** The function text of a built-in function from the registry: `CREATE OR REPLACE FUNCTION pg_catalog.now() ... LANGUAGE internal ... AS $function$now$function$`. */
    fun builtin(f: RegistryTypes.BuiltinFunction, what: String): String? {
        val major = PostgresVersion.default.major
        val kind = f.text("prokind")
        if (what == "pg_get_functiondef") {
            if (kind == "a") throw PgException("42809", "\"${f.name}\" is an aggregate function")
        }
        if ((f.text("pronargdefaults") ?: "0") != "0") throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "the definition of \"${f.name}\" has argument defaults, which are not written yet")
        val types = (f.text("proargtypes") ?: "").split(' ').filter { it.isNotEmpty() }.map { RegistryTypes.typeName(major, it.toLong()) }
        val names = f.text("proargnames")?.removeSurrounding("{", "}")?.split(',')?.map { it.trim('"') }
        val modes = f.text("proargmodes")?.removeSurrounding("{", "}")?.split(',')
        if (modes != null && modes.any { it != "i" }) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "the definition of \"${f.name}\" has output arguments, which are not written yet")
        fun args(identity: Boolean) = types.indices.joinToString(", ") { i -> (if (!identity && names != null && names[i].isNotEmpty()) names[i] + " " else "") + types[i] }
        val result = (if (f.text("proretset") == "true") "SETOF " else "") + RegistryTypes.typeName(major, f.text("prorettype")!!.toLong())
        return when (what) {
            "pg_get_function_arguments" -> args(false)
            "pg_get_function_identity_arguments" -> args(true)
            "pg_get_function_result" -> if (kind == "p") null else result
            else -> buildString {
                append("CREATE OR REPLACE ").append(if (kind == "p") "PROCEDURE" else "FUNCTION").append(" pg_catalog.").append(ident(f.name)).append("(").append(args(false)).append(")\n")
                if (kind != "p") append(" RETURNS ").append(result).append("\n")
                append(" LANGUAGE ").append(when (f.text("prolang")) { "12" -> "internal"; "13" -> "c"; "14" -> "sql"; else -> "plpgsql" }).append("\n")
                val opts = ArrayList<String>()
                if (kind == "w") opts += "WINDOW"
                when (f.text("provolatile")) { "i" -> opts += "IMMUTABLE"; "s" -> opts += "STABLE" }
                when (f.text("proparallel")) { "s" -> opts += "PARALLEL SAFE"; "r" -> opts += "PARALLEL RESTRICTED" }
                if (f.text("proisstrict") == "true") opts += "STRICT"
                if (f.text("proleakproof") == "true") opts += "LEAKPROOF"
                if (f.text("prosecdef") == "true") opts += "SECURITY DEFINER"
                val cost = f.text("procost")?.toDoubleOrNull() ?: 1.0; val defaultCost = if (f.text("prolang") == "12" || f.text("prolang") == "13") 1.0 else 100.0
                if (cost != defaultCost) opts += "COST " + (if (cost == Math.floor(cost)) cost.toLong().toString() else cost.toString())
                val rows = f.text("prorows")?.toDoubleOrNull() ?: 0.0
                if (f.text("proretset") == "true" && rows != 1000.0 && rows != 0.0) opts += "ROWS " + (if (rows == Math.floor(rows)) rows.toLong().toString() else rows.toString())
                f.text("prosupport")?.takeIf { it != "0" }?.let { sup -> opts += "SUPPORT " + (RegistryTypes.functionByOid(major, sup.toLong())?.name ?: sup) }
                if (opts.isNotEmpty()) append(" ").append(opts.joinToString(" ")).append("\n")
                append("AS \$function\$").append(f.text("prosrc")).append("\$function\$\n")
            }
        }
    }

    fun ident(s: String): String = Library.quoteIdent(s)
    private fun typeName(t: PgType): String = TypeSupport.display(t)

    /** `name type [DEFAULT expr]` of every parameter (with modes), the way `pg_get_function_arguments` prints them. */
    fun arguments(fn: UserFunction, identityOnly: Boolean = false): String = fn.params.filter { it.mode != "TABLE" && (!identityOnly || it.mode != "OUT") }.joinToString(", ") { p ->
        val sb = StringBuilder()
        when (p.mode) { "OUT" -> sb.append("OUT "); "INOUT" -> sb.append("INOUT "); "VARIADIC" -> sb.append("VARIADIC "); "IN" -> if (fn.procedure && !identityOnly) sb.append("IN ") }          // a procedure's IN is written out
        if (p.name != null) sb.append(ident(p.name)).append(' ')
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
