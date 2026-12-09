// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.sql.Expr

/** Rewrites a tree of the parser's classes (plain data classes): a node the function answers for is replaced, every other node is rebuilt when something below it changed. */
internal object ExprRewrite {
    /** Renames column [from] to [to]: a reference with no qualifier, or one qualified by [table]; below a subquery only the qualified ones count (the others belong to the subquery's own tables). */
    fun renameColumn(e: Expr, from: String, to: String, table: String): Expr {
        // the table can also be read under an alias inside a subquery of the expression (`FROM t q`): those references are the same column
        val names = hashSetOf(table)
        AstWalk.visit(e) { n, _ -> if (n is com.sunbeamforce.lethe.sql.TableRef && n.name.name == table) names += n.alias ?: table }
        return map(e, false) { node, inSub -> if (node is Expr.ColumnRef && node.name == from && ((node.qualifier == null && !inSub) || node.qualifier in names)) node.copy(name = to) else null } as Expr
    }

    private fun map(n: Any?, inSub: Boolean, f: (Any, Boolean) -> Any?): Any? = when (n) {
        null, is String, is Number, is Boolean, is Char, is Enum<*> -> n
        is List<*> -> { var changed = false; val out = n.map { x -> map(x, inSub, f).also { if (it !== x) changed = true } }; if (changed) out else n }
        is Pair<*, *> -> { val a = map(n.first, inSub, f); val b = map(n.second, inSub, f); if (a === n.first && b === n.second) n else Pair(a, b) }
        else -> if (!n.javaClass.name.startsWith("com.sunbeamforce.lethe.sql")) n else f(n, inSub) ?: rebuild(n, inSub, f)
    }

    private fun rebuild(n: Any, inSub: Boolean, f: (Any, Boolean) -> Any?): Any {
        val fields = n.javaClass.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
        if (fields.isEmpty()) return n
        val below = inSub || n is Expr.SubQuery
        var changed = false
        val values = fields.map { fld -> fld.isAccessible = true; val old = fld.get(n); map(old, below, f).also { if (it !== old) changed = true } }
        if (!changed) return n
        val ctor = n.javaClass.declaredConstructors.firstOrNull { c -> !c.isSynthetic && c.parameterCount == fields.size && c.parameterTypes.none { it.name.endsWith("DefaultConstructorMarker") } }
            ?: throw IllegalStateException("cannot rebuild ${n.javaClass.simpleName}")
        return ctor.newInstance(*values.toTypedArray())
    }
}
