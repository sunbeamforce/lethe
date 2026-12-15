// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json

/** The `hstore` extension: the operators and functions on [PgHstore] values (the type itself is [Hstore]). */
internal object Hstores {
    private fun installed() = PlScopes.session.get()?.db?.extensions?.containsKey("hstore") == true
    private val textArray = ArrayType(Text)
    private fun isText(b: Bound) = TypeSupport.isTextLike(b.type)
    private fun isTextArray(b: Bound) = (b.type as? ArrayType)?.element?.let { TypeSupport.isTextLike(it) } == true
    private fun isHstore(b: Bound) = b.type === Hstore

    @Suppress("UNCHECKED_CAST") private fun h(v: Any?) = v as PgHstore
    private fun strings(v: Any?): List<String?> = (v as List<*>).map { it?.toString() }
    private fun textList(l: List<String?>): List<Any?> = l

    /** `hstore(text[])`: a one-dimensional array of alternating keys and values, or a two-dimensional array of pairs. */
    private fun fromArray(v: List<*>): PgHstore {
        val dims = ArrayValues.dims(v); val m = LinkedHashMap<String, String?>()
        if (dims.size > 2) throw PgException("2202E", "wrong number of array subscripts")
        if (dims.size == 2 && dims[1] != 2) throw PgException("2202E", "array must have two columns")
        if (dims.size < 2 && v.size % 2 != 0) throw PgException("2202E", "array must have even number of elements")
        var i = 0
        while (i < v.size) {
            val k = v[i] ?: throw PgException("22004", "null value not allowed for hstore key")
            m.putIfAbsent(k.toString(), v[i + 1]?.toString()); i += 2
        }
        return PgHstore(m)
    }
    private fun fromTwoArrays(keys: List<*>, values: List<*>?): PgHstore {
        if (values != null && keys.size != values.size) throw PgException("2202E", "arrays must have same bounds")
        val m = LinkedHashMap<String, String?>()
        for ((i, k) in keys.withIndex()) m.putIfAbsent((k ?: throw PgException("22004", "null value not allowed for hstore key")).toString(), values?.get(i)?.toString())
        return PgHstore(m)
    }
    private fun pair(m: Map<String, String?>) = PgHstore(m)
    private fun jsonValue(s: String?, loose: Boolean): Json = when {
        s == null -> Json.Null
        loose && (s == "t") -> Json.Bool(true)
        loose && (s == "f") -> Json.Bool(false)
        loose && Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?").matches(s) -> Json.Num(s)
        else -> Json.Str(s)
    }
    private fun toJson(h: PgHstore, loose: Boolean): Json.Obj = Json.Obj(LinkedHashMap<String, Json>().also { m -> for ((k, v) in h.map) m[k] = jsonValue(v, loose) })

    fun binary(a: Analyzer, op: String, l: Bound, r: Bound): Bound? {
        if (!installed() || (!isHstore(l) && !isHstore(r))) return null
        fun unknown(b: Bound) = b.type === UnknownType
        fun call(type: PgType, x: Bound, y: Bound, strict: Boolean = true, f: (Any?, Any?) -> Any?) = BCall(type, listOf(x, y), strict, op) { v, _ -> f(v[0], v[1]) }
        val lh = if (isHstore(l)) l else if (unknown(l)) a.coerce(l, Hstore) else return null
        val rIsH = isHstore(r)
        return when (op) {
            "->" -> {
                if (isHstore(l).not()) return null
                if (isTextArray(r)) call(textArray, l, r) { x, y -> strings(y).map { k -> k?.let { h(x).map[it] } } }
                else call(Text, l, a.coerce(r, Text)) { x, y -> h(x).map[y as String] }
            }
            "||" -> { val rr = if (rIsH) r else if (unknown(r)) a.coerce(r, Hstore) else return null; call(Hstore, lh, rr) { x, y -> pair(h(x).map + h(y).map) } }
            "?" -> { if (!isHstore(l)) return null; call(Bool, l, a.coerce(r, Text)) { x, y -> h(x).map.containsKey(y as String) } }
            "?|" -> { if (!isHstore(l)) return null; call(Bool, l, a.coerce(r, textArray)) { x, y -> strings(y).any { it != null && h(x).map.containsKey(it) } } }
            "?&" -> { if (!isHstore(l)) return null; call(Bool, l, a.coerce(r, textArray)) { x, y -> strings(y).all { it != null && h(x).map.containsKey(it) } } }
            "@>", "<@" -> {
                val rr = if (rIsH) r else if (unknown(r)) a.coerce(r, Hstore) else return null
                val contains = { big: PgHstore, small: PgHstore -> small.map.all { (k, v) -> big.map.containsKey(k) && big.map[k] == v } }
                if (op == "@>") call(Bool, lh, rr) { x, y -> contains(h(x), h(y)) } else call(Bool, lh, rr) { x, y -> contains(h(y), h(x)) }
            }
            "-" -> {
                if (!isHstore(l)) return null
                when {
                    isTextArray(r) -> call(Hstore, l, r) { x, y -> val d = strings(y).toSet(); pair(h(x).map.filterKeys { it !in d }) }
                    rIsH -> call(Hstore, l, r) { x, y -> pair(h(x).map.filter { (k, v) -> !(h(y).map.containsKey(k) && h(y).map[k] == v) }) }
                    unknown(r) -> call(Hstore, l, a.coerce(r, Hstore)) { x, y -> pair(h(x).map.filter { (k, v) -> !(h(y).map.containsKey(k) && h(y).map[k] == v) }) }          // an unknown literal reads as an hstore
                    else -> call(Hstore, l, a.coerce(r, Text)) { x, y -> pair(h(x).map - (y as String)) }
                }
            }
            "%%" -> null
            else -> null
        }
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (!installed()) return null
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        fun need(vararg n: Int) { if (args.size !in n) noFn() }
        fun hs(i: Int): Bound = if (isHstore(args[i]) || args[i].type === UnknownType) a.coerce(args[i], Hstore) else noFn()
        fun txt(i: Int) = a.coerce(args[i], Text)
        fun fn(type: PgType, vararg bs: Bound, strict: Boolean = true, f: (Array<Any?>) -> Any?) = BCall(type, bs.toList(), strict, name) { v, _ -> f(v) }
        return when (name) {
            "hstore" -> when {
                args.size == 1 && args[0].type is ArrayType -> fn(Hstore, args[0]) { v -> fromArray(v[0] as List<*>) }
                args.size == 1 && args[0].type is RecordType -> {
                    val rt = args[0].type as RecordType
                    BCall(Hstore, listOf(args[0]), true, name) { v, c ->
                        val row = v[0] as List<*>
                        pair(rt.fields.indices.associate { i -> rt.fields[i].first to row[i]?.let { x -> rt.fields[i].second.format(x, c.env.session) } })
                    }
                }
                args.size == 2 && args[0].type is ArrayType -> fn(Hstore, args[0], a.coerce(args[1], textArray)) { v -> fromTwoArrays(v[0] as List<*>, v[1] as List<*>) }
                args.size == 2 -> fn(Hstore, txt(0), txt(1), strict = false) { v -> (v[0] as String?)?.let { k -> pair(mapOf(k to (v[1] as String?))) } }
                else -> noFn()
            }
            "akeys" -> { need(1); fn(textArray, hs(0)) { v -> h(v[0]).map.keys.toList() } }
            "avals" -> { need(1); fn(textArray, hs(0)) { v -> h(v[0]).map.values.toList() } }
            "hstore_to_array" -> { need(1); fn(textArray, hs(0)) { v -> h(v[0]).map.flatMap { (k, x) -> listOf(k, x) } } }
            "hstore_to_matrix" -> { need(1); fn(textArray, hs(0)) { v -> val m = h(v[0]).map; if (m.isEmpty()) emptyList<Any?>() else PgArray(intArrayOf(m.size, 2), intArrayOf(1, 1), m.flatMap { (k, x) -> listOf(k, x) }) } }
            "exist", "exists" -> { need(2); fn(Bool, hs(0), txt(1)) { v -> h(v[0]).map.containsKey(v[1] as String) } }
            "exists_any" -> { need(2); fn(Bool, hs(0), a.coerce(args[1], textArray)) { v -> strings(v[1]).any { it != null && h(v[0]).map.containsKey(it) } } }
            "exists_all" -> { need(2); fn(Bool, hs(0), a.coerce(args[1], textArray)) { v -> strings(v[1]).all { it != null && h(v[0]).map.containsKey(it) } } }
            "defined" -> { need(2); fn(Bool, hs(0), txt(1)) { v -> h(v[0]).map[v[1] as String] != null } }
            "fetchval" -> { need(2); fn(Text, hs(0), txt(1)) { v -> h(v[0]).map[v[1] as String] } }
            "delete" -> { need(2)
                when {
                    isTextArray(args[1]) -> fn(Hstore, hs(0), args[1]) { v -> val d = strings(v[1]).toSet(); pair(h(v[0]).map.filterKeys { it !in d }) }
                    isHstore(args[1]) -> fn(Hstore, hs(0), args[1]) { v -> pair(h(v[0]).map.filter { (k, x) -> !(h(v[1]).map.containsKey(k) && h(v[1]).map[k] == x) }) }
                    else -> fn(Hstore, hs(0), txt(1)) { v -> pair(h(v[0]).map - (v[1] as String)) }
                }
            }
            "slice" -> { need(2); fn(Hstore, hs(0), a.coerce(args[1], textArray)) { v -> val src = h(v[0]).map; pair(strings(v[1]).filter { it != null && src.containsKey(it) }.associate { it!! to src[it] }) } }
            "hs_concat" -> { need(2); fn(Hstore, hs(0), hs(1)) { v -> pair(h(v[0]).map + h(v[1]).map) } }
            "hs_contains" -> { need(2); fn(Bool, hs(0), hs(1)) { v -> h(v[1]).map.all { (k, x) -> h(v[0]).map.containsKey(k) && h(v[0]).map[k] == x } } }
            "hs_contained" -> { need(2); fn(Bool, hs(0), hs(1)) { v -> h(v[0]).map.all { (k, x) -> h(v[1]).map.containsKey(k) && h(v[1]).map[k] == x } } }
            "tconvert" -> { need(2); fn(Hstore, txt(0), txt(1), strict = false) { v -> pair(mapOf((v[0] as String) to (v[1] as String?))) } }
            "hstore_to_json", "hstore_to_json_loose" -> { need(1); val loose = name.endsWith("loose"); fn(JsonType, hs(0)) { v -> JsonTexts.compact(toJson(h(v[0]), loose)) } }
            "hstore_to_jsonb", "hstore_to_jsonb_loose" -> { need(1); val loose = name.endsWith("loose"); fn(Jsonb, hs(0)) { v -> JsonbValue(Jsonb.normalize(toJson(h(v[0]), loose))) } }
            else -> null
        }
    }
}

/** JSON text the way `json` values written by functions look: no spaces after separators except the one PostgreSQL's `hstore_to_json` writes. */
internal object JsonTexts {
    fun compact(j: Json): String = when (j) {
        is Json.Obj -> j.fields.entries.joinToString(", ", "{", "}") { (k, v) -> quote(k) + ": " + compact(v) }
        is Json.Str -> quote(j.value)
        is Json.Num -> j.text
        is Json.Bool -> j.value.toString()
        else -> "null"
    }
    private fun quote(s: String): String { val sb = StringBuilder("\""); for (c in s) when (c) { '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t"); else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c) }; return sb.append('"').toString() }
}
