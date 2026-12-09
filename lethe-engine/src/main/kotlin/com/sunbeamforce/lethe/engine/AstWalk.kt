// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.sql.Expr

/** Walks any tree of the parser's classes (they are plain data classes) and shows each node; [inSub] tells that the node is below a subquery. Used to find what a stored expression reads. */
internal object AstWalk {
    fun visit(root: Any?, visit: (Any, Boolean) -> Unit) = walk(root, false, visit)

    private fun walk(n: Any?, inSub: Boolean, visit: (Any, Boolean) -> Unit) {
        when (n) {
            null, is String, is Number, is Boolean, is Char, is Enum<*> -> return
            is Iterable<*> -> n.forEach { walk(it, inSub, visit) }
            is Map<*, *> -> n.values.forEach { walk(it, inSub, visit) }
            is Pair<*, *> -> { walk(n.first, inSub, visit); walk(n.second, inSub, visit) }
            else -> {
                if (!n.javaClass.name.startsWith("com.sunbeamforce.lethe.sql")) return
                visit(n, inSub)
                val below = inSub || n is Expr.SubQuery
                var c: Class<*>? = n.javaClass
                while (c != null && c.name.startsWith("com.sunbeamforce.lethe.sql")) {
                    for (f in c.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        f.isAccessible = true
                        walk(f.get(n), below, visit)
                    }
                    c = c.superclass
                }
            }
        }
    }
}
