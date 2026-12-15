// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** The `ltree` extension: the operators and functions on [PgLtree], [PgLquery] and [PgLtxtquery] values and arrays of them (the types are in LtreeTypes.kt). */
internal object Ltrees {
    private fun installed() = PlScopes.session.get()?.db?.extensions?.containsKey("ltree") == true
    private val lt = LtreeType; private val lq = LqueryType; private val tx = LtxtqueryType
    private val ltArray = ArrayType(LtreeType); private val lqArray = ArrayType(LqueryType)
    /** `@>` and `<@` between an array of ltree and an ltree (or a literal): the extension's operators, not the ones every array has. */
    fun ownsArrayOperator(op: String, l: PgType, r: PgType): Boolean {
        if (!installed() || (op != "@>" && op != "<@")) return false
        fun scalar(t: PgType) = t === lt || t === UnknownType
        return (l is ArrayType && l.element === lt && scalar(r)) || (r is ArrayType && r.element === lt && scalar(l) && l !== UnknownType)
    }
    fun isFamily(t: PgType) = t === lt || t === lq || t === tx || (t is ArrayType && (t.element === lt || t.element === lq))

    private fun l(v: Any?) = v as PgLtree
    @Suppress("UNCHECKED_CAST") private fun list(v: Any?) = v as List<Any?>

    private fun ambiguous(op: String, l: Bound, r: Bound): Nothing =
        throw PgException("42725", "operator is not unique: ${TypeSupport.display(l.type)} $op ${TypeSupport.display(r.type)}").also { it.hint = "Could not choose a best candidate operator. You might need to add explicit type casts." }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        if (!installed() || (!isFamily(l0.type) && !isFamily(r0.type))) return null
        var l = l0; var r = r0
        fun unknown(b: Bound) = b.type === UnknownType
        fun call(type: PgType, x: Bound, y: Bound, f: (Any?, Any?) -> Any?) = BCall(type, listOf(x, y), true, op) { v, _ -> f(v[0], v[1]) }
        val lte = l.type
        // an unknown literal takes the type the other operand's operator needs
        if (op in setOf("~", "@", "?") && unknown(l) && isFamily(r.type)) ambiguous(op, l, r)
        if (unknown(r) && isFamily(l.type)) {
            val want: PgType? = when {
                lte === lt && op == "~" -> lq; lte === lt && op == "@" -> tx; lte === lt && op == "?" -> lqArray
                lte === lt && op in setOf("@>", "<@", "||", "=", "<>", "<", "<=", ">", ">=") -> lt
                lte === lq && op == "~" -> lt; lte === tx && op == "@" -> lt; lte === lqArray && op == "?" -> lt
                lte is ArrayType && lte.element === lt && op in setOf("@>", "<@", "?@>", "?<@") -> lt
                lte is ArrayType && lte.element === lt && op in setOf("~", "?~") -> lq
                lte is ArrayType && lte.element === lt && op in setOf("@", "?@") -> tx
                lte is ArrayType && lte.element === lt && op == "?" -> lqArray
                else -> null
            }
            if (want != null) r = a.coerce(r, want)
        }
        if (unknown(l) && isFamily(r.type)) {
            val want: PgType? = when {
                r.type === lt && op in setOf("@>", "<@", "||", "=", "<>", "<", "<=", ">", ">=") -> lt
                else -> null
            }
            if (want != null) l = a.coerce(l, want)
        }
        val lt0 = l.type; val rt0 = r.type
        fun isArr(t: PgType, e: PgType) = t is ArrayType && t.element === e
        // text with an ltree: the text is read as an ltree
        if (op == "||") {
            if (lt0 === lt && (rt0 === lt || TypeSupport.isTextLike(rt0))) return call(lt, l, a.coerce(r, lt)) { x, y -> PgLtree(l(x).labels + l(y).labels) }
            if (rt0 === lt && TypeSupport.isTextLike(lt0)) return call(lt, a.coerce(l, lt), r) { x, y -> PgLtree(l(x).labels + l(y).labels) }
            return null
        }
        return when {
            lt0 === lt && rt0 === lt && op == "@>" -> call(Bool, l, r) { x, y -> l(x).isPrefixOf(l(y)) }
            lt0 === lt && rt0 === lt && op == "<@" -> call(Bool, l, r) { x, y -> l(y).isPrefixOf(l(x)) }
            lt0 === lt && rt0 === lq && op == "~" -> call(Bool, l, r) { x, y -> (y as PgLquery).matches(l(x)) }
            lt0 === lq && rt0 === lt && op == "~" -> call(Bool, l, r) { x, y -> (x as PgLquery).matches(l(y)) }
            lt0 === lt && isArr(rt0, lq) && op == "?" -> call(Bool, l, r) { x, y -> list(y).any { it != null && (it as PgLquery).matches(l(x)) } }
            isArr(lt0, lq) && rt0 === lt && op == "?" -> call(Bool, l, r) { x, y -> list(x).any { it != null && (it as PgLquery).matches(l(y)) } }
            lt0 === lt && rt0 === tx && op == "@" -> call(Bool, l, r) { x, y -> (y as PgLtxtquery).matches(l(x)) }
            lt0 === tx && rt0 === lt && op == "@" -> call(Bool, l, r) { x, y -> (x as PgLtxtquery).matches(l(y)) }
            // arrays of ltree
            isArr(lt0, lt) && rt0 === lt && op == "@>" -> call(Bool, l, r) { x, y -> list(x).any { it != null && l(it).isPrefixOf(l(y)) } }
            isArr(lt0, lt) && rt0 === lt && op == "<@" -> call(Bool, l, r) { x, y -> list(x).any { it != null && l(y).isPrefixOf(l(it)) } }
            lt0 === lt && isArr(rt0, lt) && op == "<@" -> call(Bool, l, r) { x, y -> list(y).any { it != null && l(it).isPrefixOf(l(x)) } }
            lt0 === lt && isArr(rt0, lt) && op == "@>" -> call(Bool, l, r) { x, y -> list(y).any { it != null && l(x).isPrefixOf(l(it)) } }
            isArr(lt0, lt) && rt0 === lq && op == "~" -> call(Bool, l, r) { x, y -> list(x).any { it != null && (y as PgLquery).matches(l(it)) } }
            lt0 === lq && isArr(rt0, lt) && op == "~" -> call(Bool, l, r) { x, y -> list(y).any { it != null && (x as PgLquery).matches(l(it)) } }
            isArr(lt0, lt) && isArr(rt0, lq) && op == "?" -> call(Bool, l, r) { x, y -> list(x).any { e -> e != null && list(y).any { q -> q != null && (q as PgLquery).matches(l(e)) } } }
            isArr(lt0, lq) && isArr(rt0, lt) && op == "?" -> call(Bool, l, r) { x, y -> list(y).any { e -> e != null && list(x).any { q -> q != null && (q as PgLquery).matches(l(e)) } } }
            isArr(lt0, lt) && rt0 === tx && op == "@" -> call(Bool, l, r) { x, y -> list(x).any { it != null && (y as PgLtxtquery).matches(l(it)) } }
            lt0 === tx && isArr(rt0, lt) && op == "@" -> call(Bool, l, r) { x, y -> list(y).any { it != null && (x as PgLtxtquery).matches(l(it)) } }
            isArr(lt0, lt) && rt0 === lt && op == "?@>" -> call(lt, l, r) { x, y -> list(x).firstOrNull { it != null && l(it).isPrefixOf(l(y)) } }
            isArr(lt0, lt) && rt0 === lt && op == "?<@" -> call(lt, l, r) { x, y -> list(x).firstOrNull { it != null && l(y).isPrefixOf(l(it)) } }
            isArr(lt0, lt) && rt0 === lq && op == "?~" -> call(lt, l, r) { x, y -> list(x).firstOrNull { it != null && (y as PgLquery).matches(l(it)) } }
            isArr(lt0, lt) && rt0 === tx && op == "?@" -> call(lt, l, r) { x, y -> list(x).firstOrNull { it != null && (y as PgLtxtquery).matches(l(it)) } }
            else -> null
        }
    }

    private fun invalid(): Nothing = throw PgException("22023", "invalid positions")

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (!installed()) return null
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        fun ltree(i: Int): Bound = if (args[i].type === lt || args[i].type === UnknownType) a.coerce(args[i], lt) else noFn()
        fun int(i: Int): Bound = a.coerce(args[i], Int4)
        fun fn(type: PgType, vararg bs: Bound, f: (Array<Any?>) -> Any?) = BCall(type, bs.toList(), true, name) { v, _ -> f(v) }
        return when (name) {
            "nlevel" -> { if (args.size != 1) noFn(); fn(Int4, ltree(0)) { v -> l(v[0]).labels.size } }
            "subltree" -> { if (args.size != 3) noFn(); fn(lt, ltree(0), int(1), int(2)) { v ->
                val t = l(v[0]); val start = v[1] as Int; val end = v[2] as Int
                if (start < 0 || end < 0 || start > t.labels.size || start > end) invalid()
                PgLtree(t.labels.subList(start, minOf(end, t.labels.size))) } }
            "subpath" -> { if (args.size !in 2..3) noFn(); val ins = listOf(ltree(0), int(1)) + (if (args.size == 3) listOf(int(2)) else emptyList()); BCall(lt, ins, true, name) { v, _ ->
                val t = l(v[0]); val n = t.labels.size; var start = v[1] as Int
                if (start < 0) { start += n; if (start < 0) { if (PostgresVersion.default.major >= 19) invalid() else start = Math.floorMod(start, maxOf(n, 1)) } }          // a negative offset counts from the end (before 19 an offset past the start wraps)
                var end = if (args.size == 3) { val len = v[2] as Int; if (len < 0) n + len else start + len } else n
                if (start >= n || end < 0) invalid()
                if (end > n) end = n
                if (end < start) invalid()
                PgLtree(t.labels.subList(start, end)) } }
            "index" -> { if (args.size !in 2..3) noFn(); val ins = listOf(ltree(0), ltree(1)) + (if (args.size == 3) listOf(int(2)) else emptyList()); BCall(Int4, ins, true, name) { v, _ ->
                val t = l(v[0]).labels; val s = l(v[1]).labels; var offset = if (args.size == 3) v[2] as Int else 0
                if (offset < 0) { offset += t.size; if (offset < 0) offset = 0 }
                if (s.isEmpty() || s.size > t.size) return@BCall -1
                var found = -1
                for (i in offset..t.size - s.size) if (s.indices.all { t[i + it] == s[it] }) { found = i; break }
                found } }
            "text2ltree" -> { if (args.size != 1) noFn(); fn(lt, a.coerce(args[0], Text)) { v -> PgLtree.parse(v[0] as String) } }
            "ltree2text" -> { if (args.size != 1) noFn(); fn(Text, ltree(0)) { v -> l(v[0]).toString() } }
            "lca" -> {
                if (args.size == 1 && (args[0].type is ArrayType || args[0].type === UnknownType)) {
                    BCall(lt, listOf(a.coerce(args[0], ltArray)), true, name) { v, _ ->
                        val items = list(v[0]); if (items.isEmpty()) return@BCall null
                        if (items.any { it == null }) throw PgException("22004", "array must not contain nulls")
                        lca(items.map { l(it) }) }
                } else if (args.size in 2..8) BCall(lt, args.indices.map { ltree(it) }, true, name) { v, _ -> lca(v.map { l(it) }) }
                else noFn()
            }
            else -> null
        }
    }

    /** The longest path that begins every one of [paths] and is shorter than each of them (the lowest common ancestor). */
    private fun lca(paths: List<PgLtree>): PgLtree {
        val limit = paths.minOf { it.labels.size } - 1
        var n = 0
        while (n < limit && paths.all { it.labels[n] == paths[0].labels[n] }) n++
        return PgLtree(paths[0].labels.subList(0, maxOf(n, 0)))
    }
}
