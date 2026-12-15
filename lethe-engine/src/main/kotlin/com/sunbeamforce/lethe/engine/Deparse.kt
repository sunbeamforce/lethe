// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr

/** Renders an expression back to SQL the way `pg_get_expr` shows column defaults, check constraints and index predicates (close to Postgres's own text, which clients mostly pass through). */
internal object Deparse {
    fun expr(e: Expr, columnType: PgType? = null): String = when (e) {
        is Expr.Const -> when (e.kind) {
            Expr.Const.Kind.NULL -> "NULL"
            Expr.Const.Kind.STRING -> "'" + e.text!!.replace("'", "''") + "'" + (columnType?.let { "::" + pgName(it) } ?: "::text")
            Expr.Const.Kind.BOOLEAN -> e.text!!
            else -> e.text!!
        }
        is Expr.ColumnRef -> if (e.qualifier != null && e.qualifier!!.lowercase() in setOf("old", "new")) e.qualifier!!.lowercase() + "." + e.name else e.name          // OLD and NEW keep their prefix, as in a trigger's WHEN
        is Expr.Distinct -> "(" + expr(e.left) + " IS " + (if (e.negated) "NOT " else "") + "DISTINCT FROM " + expr(e.right) + ")"
        is Expr.Param -> "$" + e.number
        is Expr.Cast -> "(" + expr(e.arg) + ")::" + typeName(e.type)
        is Expr.Binary -> "(" + expr(e.left) + " " + e.op + " " + expr(e.right) + ")"
        is Expr.Unary -> e.op + expr(e.arg)
        is Expr.And -> e.args.joinToString(" AND ") { expr(it) }.let { if (e.args.size > 1) "($it)" else it }
        is Expr.Or -> "(" + e.args.joinToString(" OR ") { expr(it) } + ")"
        is Expr.Not -> "(NOT " + expr(e.arg) + ")"
        is Expr.IsNull -> "(" + expr(e.arg) + " IS " + (if (e.negated) "NOT " else "") + "NULL)"
        is Expr.Call -> if (e.name.name == "nextval") "nextval('" + ((e.args.firstOrNull() as? Expr.Const)?.text?.removePrefix("public.")?.replace(TEMP_PREFIX, "") ?: "") + "'::regclass)"
                        else e.name.name + "(" + (if (e.star) "*" else e.args.joinToString(", ") { expr(it) }) + ")"
        is Expr.Coalesce -> "COALESCE(" + e.args.joinToString(", ") { expr(it) } + ")"
        is Expr.In -> "(" + expr(e.arg) + (if (e.negated) " <> ALL (ARRAY[" else " = ANY (ARRAY[") + e.values.joinToString(", ") { expr(it) } + "]))"
        else -> "..."
    }

    private fun pgName(t: PgType): String = when (t) {
        is CharType -> "bpchar"; is VarcharType -> "character varying"; is NumericType -> "numeric"
        is EnumType -> qualified(t.schema, TypeSupport.display(t)); is DomainType -> qualified(t.schema, TypeSupport.display(t))
        else -> TypeSupport.display(t)
    }

    /** A user type's name with its schema unless the schema is on the search path (as the server writes it). */
    private fun qualified(schema: String, name: String): String = if (PlScopes.session.get()?.relationPath()?.contains(schema) != false) name else "$schema.$name"

    private fun typeName(t: com.sunbeamforce.lethe.sql.TypeRef): String = when (t.name) { "int4" -> "integer"; "int8" -> "bigint"; "int2" -> "smallint"; "bool" -> "boolean"; "float8" -> "double precision"; "float4" -> "real"; "varchar" -> "character varying"; "timestamptz" -> "timestamp with time zone"; else -> t.name } + (if (t.mods.isEmpty()) "" else "(" + t.mods.joinToString(",") + ")")
}

private val TEMP_PREFIX = Regex("^pg_temp_[0-9]+\\.")
