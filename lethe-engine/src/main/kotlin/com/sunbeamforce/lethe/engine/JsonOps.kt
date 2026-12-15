// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.JsonReader

/** Operators and functions on `json` and `jsonb`. A jsonb value is its normalised text; each operation parses it, works on the [Json] tree and renders the result. */
internal object JsonOps {
    private val binaryOps = setOf("->", "->>", "#>", "#>>", "@>", "<@", "?", "?|", "?&", "#-")

    private fun isJson(t: PgType) = t === Jsonb || t === JsonType
    private fun err(op: String, l: PgType, r: PgType?): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l)} $op ${r?.let { TypeSupport.display(it) } ?: ""}".trimEnd()).also { it.hint = "No operator matches the given name and argument types. You might need to add explicit type casts." }

    fun parse(v: Any?): Json = if (v is JsonbValue) v.json else JsonReader.parse(v as String)
    private fun jb(j: Json) = Jsonb.normalize(j)
    private fun jv(j: Json) = JsonbValue(Jsonb.normalize(j))
    /** The text of a value as `->>` shows it: a string without quotes, JSON null as SQL NULL, anything else in its JSON form. */
    private fun asText(j: Json?): String? = when (j) { null, Json.Null -> null; is Json.Str -> j.value; else -> jb(j) }

    /** Is this a call the JSON code handles (the operator and its operand types)? */
    fun handlesBinary(op: String, l: PgType, r: PgType): Boolean = when (op) {
        in binaryOps -> true
        "||", "-" -> l === Jsonb || (r === Jsonb && op == "||")
        "@?", "@@" -> l === Jsonb
        else -> false
    }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound {
        val lt = l0.type
        if (op == "@?" || op == "@@") {
            val target = if (lt === UnknownType) a.coerce(l0, Jsonb) else l0
            if (target.type !== Jsonb) err(op, lt, r0.type)
            val path = a.coerce(r0, JsonPathType)
            return BCall(Bool, listOf(target, path), true, op) { v, _ -> pathResult(if (op == "@?") "jsonb_path_exists" else "jsonb_path_match", parse(v[0]), v[1] as JsonPathValue, null, true) }
        }
        val left = if (lt === UnknownType) a.coerce(l0, Jsonb) else l0
        if (!isJson(left.type)) { if (op == "||" && r0.type === Jsonb) { /* text || jsonb falls through below */ } else err(op, lt, r0.type) }
        val raw = left.type === JsonType
        if (raw && op !in setOf("->", "->>", "#>", "#>>")) err(op, lt, r0.type)
        if (raw) return rawBinary(a, op, left, r0)
        fun fn(type: PgType, r: Bound, impl: (Json, Any) -> Any?) = BCall(type, listOf(left, r), true, op) { v, _ -> impl(parse(v[0]), v[1]!!) }
        val fieldType = if (raw) JsonType else Jsonb
        fun out(j: Json?): Any? = if (j == null) null else if (raw) jb(j) else jv(j)
        return when (op) {
            "->" -> {
                val rt = r0.type
                if (TypeSupport.isInteger(rt)) fn(fieldType, a.coerce(r0, Int4)) { j, k -> out(element(j, (k as Number).toInt())) }
                else if (TypeSupport.isTextLike(rt) || rt === UnknownType) fn(fieldType, a.coerce(r0, Text)) { j, k -> out(field(j, k as String)) }
                else err(op, lt, rt)
            }
            "->>" -> {
                val rt = r0.type
                if (TypeSupport.isInteger(rt)) fn(Text, a.coerce(r0, Int4)) { j, k -> asText(element(j, (k as Number).toInt())) }
                else if (TypeSupport.isTextLike(rt) || rt === UnknownType) fn(Text, a.coerce(r0, Text)) { j, k -> asText(field(j, k as String)) }
                else err(op, lt, rt)
            }
            "#>" -> fn(fieldType, a.coerce(r0, ArrayType(Text))) { j, p -> out(atPath(j, path(p))) }
            "#>>" -> fn(Text, a.coerce(r0, ArrayType(Text))) { j, p -> asText(atPath(j, path(p))) }
            "@>" -> fn(Bool, a.coerce(r0, Jsonb)) { j, o -> contains(j, parse(o)) }
            "<@" -> BCall(Bool, listOf(left, a.coerce(r0, Jsonb)), true, op) { v, _ -> contains(parse(v[1]), parse(v[0])) }
            "?" -> fn(Bool, a.coerce(r0, Text)) { j, k -> hasKey(j, k as String) }
            "?|" -> fn(Bool, a.coerce(r0, ArrayType(Text))) { j, ks -> (ks as List<*>).any { it != null && hasKey(j, it as String) } }
            "?&" -> fn(Bool, a.coerce(r0, ArrayType(Text))) { j, ks -> (ks as List<*>).all { it != null && hasKey(j, it as String) } }
            "||" -> BCall(Jsonb, listOf(a.coerce(l0, Jsonb), a.coerce(r0, Jsonb)), true, op) { v, _ -> jv(concat(parse(v[0]), parse(v[1]))) }
            "-" -> {
                val rt = r0.type
                when {
                    TypeSupport.isInteger(rt) -> fn(Jsonb, a.coerce(r0, Int4)) { j, k -> jv(removeIndex(j, (k as Number).toInt())) }
                    rt is ArrayType -> fn(Jsonb, a.coerce(r0, ArrayType(Text))) { j, ks -> jv((ks as List<*>).fold(j) { acc, k -> if (k == null) acc else removeKey(acc, k as String) }) }
                    TypeSupport.isTextLike(rt) || rt === UnknownType -> fn(Jsonb, a.coerce(r0, Text)) { j, k -> jv(removeKey(j, k as String)) }
                    else -> err(op, lt, rt)
                }
            }
            "#-" -> fn(Jsonb, a.coerce(r0, ArrayType(Text))) { j, p -> jv(deletePath(j, path(p), 0) ?: j) }
            else -> err(op, lt, r0.type)
        }
    }

    // ---- json (text kept as written): navigation returns the original text of a part ----
    private fun skipWs(s: String, from: Int): Int { var i = from; while (i < s.length && s[i].isWhitespace()) i++; return i }
    private fun valueEnd(s: String, start: Int): Int {
        var i = start
        when (s[i]) {
            '"' -> { i++; while (s[i] != '"') { if (s[i] == '\\') i++; i++ }; return i + 1 }
            '{', '[' -> { var depth = 0
                while (true) { val c = s[i]
                    if (c == '"') { i = valueEnd(s, i); continue }
                    if (c == '{' || c == '[') depth++ else if (c == '}' || c == ']') { depth--; if (depth == 0) return i + 1 }
                    i++ } }
            else -> { while (i < s.length && s[i] !in ",}] \t\n\r") i++; return i }
        }
    }
    private fun rawChildren(s: String): List<Pair<String?, String>> {
        var i = skipWs(s, 0); val open = s[i]
        if (open != '{' && open != '[') return emptyList()
        i = skipWs(s, i + 1); val out = ArrayList<Pair<String?, String>>()
        while (i < s.length && s[i] != '}' && s[i] != ']') {
            var key: String? = null
            if (open == '{') { val ke = valueEnd(s, i); key = (JsonReader.parse(s.substring(i, ke)) as Json.Str).value; i = skipWs(s, ke); i = skipWs(s, i + 1) }
            val ve = valueEnd(s, i); out += key to s.substring(i, ve); i = skipWs(s, ve)
            if (i < s.length && s[i] == ',') i = skipWs(s, i + 1)
        }
        return out
    }
    private fun rawIsObject(s: String) = s[skipWs(s, 0)] == '{'
    private fun rawIsArray(s: String) = s[skipWs(s, 0)] == '['
    private fun rawField(s: String, k: String): String? = if (rawIsObject(s)) rawChildren(s).lastOrNull { it.first == k }?.second else null
    private fun rawElement(s: String, i: Int): String? { if (!rawIsArray(s)) return null; val c = rawChildren(s); val ix = if (i < 0) c.size + i else i; return c.getOrNull(ix)?.second }
    private fun rawPath(s: String, p: List<String>): String? {
        var cur = s
        for (k in p) cur = (if (rawIsObject(cur)) rawField(cur, k) else if (rawIsArray(cur)) k.toIntOrNull()?.let { rawElement(cur, it) } else null) ?: return null
        return cur
    }
    private fun rawText(s: String?): String? = when { s == null -> null; s == "null" -> null; s.startsWith("\"") -> (JsonReader.parse(s) as Json.Str).value; else -> s }

    private fun rawBinary(a: Analyzer, op: String, left: Bound, r0: Bound): Bound {
        val lt = left.type; val rt = r0.type
        fun fn(type: PgType, r: Bound, impl: (String, Any) -> Any?) = BCall(type, listOf(left, r), true, op) { v, _ -> impl(v[0] as String, v[1]!!) }
        return when (op) {
            "->" -> if (TypeSupport.isInteger(rt)) fn(JsonType, a.coerce(r0, Int4)) { s, k -> rawElement(s, (k as Number).toInt()) } else if (TypeSupport.isTextLike(rt) || rt === UnknownType) fn(JsonType, a.coerce(r0, Text)) { s, k -> rawField(s, k as String) } else err(op, lt, rt)
            "->>" -> if (TypeSupport.isInteger(rt)) fn(Text, a.coerce(r0, Int4)) { s, k -> rawText(rawElement(s, (k as Number).toInt())) } else if (TypeSupport.isTextLike(rt) || rt === UnknownType) fn(Text, a.coerce(r0, Text)) { s, k -> rawText(rawField(s, k as String)) } else err(op, lt, rt)
            "#>" -> fn(JsonType, a.coerce(r0, ArrayType(Text))) { s, p -> rawPath(s, path(p)) }
            else -> fn(Text, a.coerce(r0, ArrayType(Text))) { s, p -> rawText(rawPath(s, path(p))) }
        }
    }

    // ---- navigation ----
    private fun path(p: Any): List<String> = (p as List<*>).map { it as String? ?: throw PgException("22004", "path element at position 1 is null") }
    private fun field(j: Json, k: String): Json? = (j as? Json.Obj)?.fields?.get(k)
    private fun element(j: Json, i: Int): Json? { if (j !is Json.Arr && j !is Json.Obj) return if (i == 0 || i == -1) j else null; val e = (j as? Json.Arr)?.elements ?: return null; val ix = if (i < 0) e.size + i else i; return e.getOrNull(ix) }
    private fun atPath(j: Json, p: List<String>): Json? {
        var cur: Json = j
        for (k in p) cur = when (cur) { is Json.Obj -> cur.fields[k] ?: return null; is Json.Arr -> { val i = k.toIntOrNull() ?: return null; element(cur, i) ?: return null }; else -> return null }
        return cur
    }
    private fun hasKey(j: Json, k: String): Boolean = when (j) { is Json.Obj -> k in j.fields; is Json.Arr -> j.elements.any { it is Json.Str && it.value == k }; is Json.Str -> j.value == k; else -> false }

    // ---- containment and equality ----
    private fun scalarEq(a: Json, b: Json): Boolean = when {
        a is Json.Num && b is Json.Num -> java.math.BigDecimal(a.text).compareTo(java.math.BigDecimal(b.text)) == 0
        else -> a == b
    }
    fun contains(l: Json, r: Json): Boolean = when {
        l is Json.Obj && r is Json.Obj -> r.fields.all { (k, rv) -> l.fields[k]?.let { lv -> contains(lv, rv) } ?: false }
        l is Json.Arr && r is Json.Arr -> r.elements.all { re -> l.elements.any { le -> if ((le is Json.Arr || le is Json.Obj) && le::class == re::class) contains(le, re) else if (le is Json.Arr || le is Json.Obj || re is Json.Arr || re is Json.Obj) false else scalarEq(le, re) } }
        l is Json.Arr && r !is Json.Arr && r !is Json.Obj -> l.elements.any { scalarEq(it, r) }
        l is Json.Obj || l is Json.Arr || r is Json.Obj || r is Json.Arr -> false
        else -> scalarEq(l, r)
    }

    // ---- modification ----
    private fun concat(a: Json, b: Json): Json = when {
        a is Json.Obj && b is Json.Obj -> Json.Obj(LinkedHashMap(a.fields).also { it.putAll(b.fields) })
        a is Json.Arr && b is Json.Arr -> Json.Arr(a.elements + b.elements)
        a is Json.Arr -> Json.Arr(a.elements + b)
        b is Json.Arr -> Json.Arr(listOf(a) + b.elements)
        else -> Json.Arr(listOf(a, b))
    }
    private fun removeKey(j: Json, k: String): Json = when (j) {
        is Json.Obj -> Json.Obj(LinkedHashMap(j.fields).also { it.remove(k) })
        is Json.Arr -> Json.Arr(j.elements.filterNot { it is Json.Str && it.value == k })
        else -> throw PgException("22023", "cannot delete from scalar")
    }
    private fun removeIndex(j: Json, i: Int): Json = when (j) {
        is Json.Arr -> { val ix = if (i < 0) j.elements.size + i else i; if (ix in j.elements.indices) Json.Arr(j.elements.filterIndexed { n, _ -> n != ix }) else j }
        is Json.Obj -> throw PgException("22023", "cannot delete from object using integer index")
        else -> throw PgException("22023", "cannot delete from scalar")
    }
    private fun deletePath(j: Json, p: List<String>, at: Int): Json? {
        if (at >= p.size) return j
        val k = p[at]
        return when (j) {
            is Json.Obj -> { val child = j.fields[k] ?: return null
                if (at == p.size - 1) Json.Obj(LinkedHashMap(j.fields).also { it.remove(k) })
                else deletePath(child, p, at + 1)?.let { n -> Json.Obj(LinkedHashMap(j.fields).also { it[k] = n }) } }
            is Json.Arr -> { val i = k.toIntOrNull() ?: return null; val ix = if (i < 0) j.elements.size + i else i; val child = j.elements.getOrNull(ix) ?: return null
                if (at == p.size - 1) Json.Arr(j.elements.filterIndexed { n, _ -> n != ix })
                else deletePath(child, p, at + 1)?.let { n -> Json.Arr(j.elements.mapIndexed { m, e -> if (m == ix) n else e }) } }
            else -> null
        }
    }
    /** `jsonb_set` / `jsonb_insert`: put [v] at [p] (replacing, creating a missing last key, or inserting into an array). */
    private fun setPath(j: Json, p: List<String>, at: Int, v: Json, create: Boolean, insert: Boolean, after: Boolean): Json {
        if (at >= p.size) return v
        val k = p[at]; val last = at == p.size - 1
        return when (j) {
            is Json.Obj -> {
                val existing = j.fields[k]
                if (existing == null) { if (last && create) Json.Obj(LinkedHashMap(j.fields).also { it[k] = v }) else j }
                else if (last && insert) throw PgException("22023", "cannot replace existing key").also { it.hint = "Try using the function jsonb_set to replace key value." }
                else Json.Obj(LinkedHashMap(j.fields).also { it[k] = setPath(existing, p, at + 1, v, create, insert, after) })
            }
            is Json.Arr -> {
                val i = k.toIntOrNull() ?: throw PgException("22P02", "path element at position ${at + 1} is not an integer: \"$k\"")
                val n = j.elements.size; var ix = if (i < 0) n + i else i
                if (ix < 0 || ix >= n) {
                    if (last && (create || insert)) { val list = j.elements.toMutableList(); if (ix < 0) list.add(0, v) else list.add(v); Json.Arr(list) } else j
                } else if (last) {
                    if (insert) { val list = j.elements.toMutableList(); list.add(if (after) ix + 1 else ix, v); Json.Arr(list) }
                    else Json.Arr(j.elements.mapIndexed { m, e -> if (m == ix) v else e })
                } else Json.Arr(j.elements.mapIndexed { m, e -> if (m == ix) setPath(e, p, at + 1, v, create, insert, after) else e })
            }
            else -> j
        }
    }

    private fun strip(j: Json): Json = when (j) {
        is Json.Obj -> Json.Obj(j.fields.filterValues { it !== Json.Null }.mapValues { strip(it.value) })
        is Json.Arr -> Json.Arr(j.elements.map(::strip))
        else -> j
    }

    private fun pretty(j: Json, ind: Int, sb: StringBuilder) {
        val pad = "    ".repeat(ind + 1)
        when {
            j is Json.Obj && j.fields.isNotEmpty() -> {
                val sorted = jb(j).let { parse(it) as Json.Obj }.fields.entries
                sb.append("{\n"); sorted.forEachIndexed { i, (k, v) -> sb.append(pad).append(jb(Json.Str(k))).append(": "); pretty(v, ind + 1, sb); if (i < sorted.size - 1) sb.append(","); sb.append("\n") }; sb.append("    ".repeat(ind)).append("}")
            }
            j is Json.Obj -> sb.append("{\n").append("    ".repeat(ind)).append("}")          // Postgres prints an empty object over two lines
            j is Json.Arr && j.elements.isNotEmpty() -> {
                sb.append("[\n"); j.elements.forEachIndexed { i, v -> sb.append(pad); pretty(v, ind + 1, sb); if (i < j.elements.size - 1) sb.append(","); sb.append("\n") }; sb.append("    ".repeat(ind)).append("]")
            }
            else -> sb.append(jb(j))
        }
    }

    // ---- SQL value -> JSON ----
    fun toJson(v: Any?, type: PgType, session: Session): Json = when {
        v == null -> Json.Null
        type === Bool -> Json.Bool(v as Boolean)
        type === Jsonb || type === JsonType -> parse(v)
        TypeSupport.isNumberLike(type) -> type.format(v, session).let { s -> if (s == "NaN" || s.endsWith("Infinity")) Json.Str(s) else Json.Num(s) }
        type is RecordType -> Json.Obj(LinkedHashMap<String, Json>().also { m -> (v as List<*>).forEachIndexed { i, x -> m[type.fields[i].first] = toJson(x, type.fields[i].second, session) } }).asSql()
        type is ArrayType -> ArrayValues.nest<Json>(v as List<*>, { Json.Arr(it).asSql() }) { toJson(it, type.element, session) }
        type === Timestamp -> Json.Str(type.format(v, session).replace(' ', 'T'))
        type === Timestamptz -> Json.Str(type.format(v, session).replace(' ', 'T').let { s -> if (Regex("[+-]\\d\\d$").containsMatchIn(s)) s + ":00" else s })
        else -> Json.Str(type.format(v, session))
    }

    /** `jsonb_path_exists`, `_match`, `_query_array` and `_query_first` on already evaluated arguments; null stands for SQL NULL (an error that `silent` hides). */
    private fun pathResult(fn: String, target: Json, path: JsonPathValue, vars: Json?, silent: Boolean, zone: java.time.ZoneId? = null): Any? {
        val items = try { JsonPaths.query(target, path, vars, silent, zone) } catch (e: JsonPaths.JsonPathFailed) { return when (fn) { "jsonb_path_query_array" -> jv(Json.Arr(emptyList())); else -> null } }
        return when (fn) {
            "jsonb_path_exists" -> items.isNotEmpty()
            "jsonb_path_match" -> if (items.size == 1 && items[0] is Json.Bool) (items[0] as Json.Bool).value else if (items.size == 1 && items[0] == Json.Null) null
                else if (silent) null else throw PgException("22038", "single boolean result is expected")
            "jsonb_path_query_array" -> jv(Json.Arr(items))
            else -> items.firstOrNull()?.let { jv(it) }
        }
    }

    /** `jsonb_path_*` arguments: (target jsonb, path jsonpath [, vars jsonb [, silent boolean]]). */
    fun pathArguments(a: Analyzer, name: String, args: List<Bound>): List<Bound> {
        if (args.size !in 2..4) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        if (args[1].type !== UnknownType && args[1].type !== JsonPathType) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        return listOfNotNull(a.coerce(args[0], Jsonb), a.coerce(args[1], JsonPathType), args.getOrNull(2)?.let { a.coerce(it, Jsonb) }, args.getOrNull(3)?.let { a.coerce(it, Bool) })
    }

    /** The items `jsonb_path_query` returns, as a jsonb array (the set-returning call unnests it). */
    fun pathQueryArray(a: Analyzer, name: String, args: List<Bound>): Bound {
        val bound = pathArguments(a, name, args)
        return BCall(Jsonb, bound, true, name) { v, c -> pathResult("jsonb_path_query_array", parse(v[0]), v[1] as JsonPathValue, v.getOrNull(2)?.let { parse(it) }, v.getOrNull(3) as Boolean? ?: false,
            if (name.endsWith("_tz")) c.env.session.timeZone else null) }
    }

    /**
     * `JSON_EXISTS`, `JSON_VALUE` and `JSON_QUERY` (PostgreSQL 17), which the parser hands over as `lethe_jf_<OP>_<on empty>_<on error>_<wrapper>_<quotes>` with the arguments
     * context, path, a typed NULL for the RETURNING type, the two DEFAULT expressions, then the PASSING name and value pairs. Behaviours: E error, N null, T true, F false,
     * U unknown, A empty array, O empty object, D default, X not written.
     */
    private fun jsonFunction(a: Analyzer, name: String, args: List<Bound>): Bound {
        val p = name.removePrefix("lethe_jf_").split('_')
        val op = p[0]; val onEmpty = p[1][0]; val onError = p[2][0]; val wrapper = p[3][0]; val omitQuotes = p[4] == "O"
        val label = "JSON_$op()"
        val ctx = args[0].let { b ->
            when {
                b.type === Jsonb -> b
                b.type === JsonType || b.type === UnknownType || TypeSupport.isTextLike(b.type) -> a.cast(b, Jsonb)
                else -> throw PgException(SqlState.CANNOT_COERCE, "cannot cast type ${TypeSupport.display(b.type)} to jsonb")
            }
        }
        val path = a.coerce(args[1], JsonPathType)
        val resultType: PgType = if (args[2].type !== UnknownType) args[2].type else when (op) { "EXISTS" -> Bool; "VALUE" -> Text; else -> Jsonb }
        val inputs = ArrayList<Bound>(); inputs += ctx; inputs += path
        val emptyDefault = if (onEmpty == 'D') { inputs += a.coerce(args[3], resultType); inputs.size - 1 } else -1
        val errorDefault = if (onError == 'D') { inputs += a.coerce(args[4], resultType); inputs.size - 1 } else -1
        val passing = ArrayList<Pair<String, Pair<Int, PgType>>>()
        var i = 5
        while (i + 1 < args.size) {
            val n = ((args[i] as? BConst)?.value as? String) ?: ""
            val vb = args[i + 1].let { if (it.type === UnknownType) a.coerce(it, Text) else it }
            inputs += vb; passing += n to (inputs.size - 1 to vb.type); i += 2
        }
        return BCall(resultType, inputs, false, name) { v, c ->
            val session = c.env.session
            fun jsonResult(j: Json): Any? = when {
                resultType === Jsonb -> jv(j)
                resultType === JsonType -> jb(j)
                TypeSupport.isTextLike(resultType) -> if (j is Json.Str && omitQuotes) j.value else jb(j).let { t -> BCast.convert(t, Text, resultType, true, session) }
                else -> BCast.convert(jb(j), Text, resultType, true, session)
            }
            fun behaviour(code: Char, default: Int, dflt: Char, original: PgException?): Any? = when (if (code == 'X') dflt else code) {
                'E' -> throw original ?: PgException("22035", "no SQL/JSON item found for specified path")
                'T' -> if (resultType === Bool || op != "EXISTS") true else BCast.convert(true, Bool, resultType, true, session)
                'F' -> if (resultType === Bool || op != "EXISTS") false else BCast.convert(false, Bool, resultType, true, session)
                'A' -> jsonResult(Json.Arr(emptyList())); 'O' -> jsonResult(Json.Obj(emptyMap()))
                'D' -> v[default]
                else -> null
            }
            if (v[0] == null || v[1] == null) return@BCall null
            val vars = if (passing.isEmpty()) null else Json.Obj(LinkedHashMap<String, Json>().also { m -> for ((n, iv) in passing) m[n] = toJson(v[iv.first], iv.second, session) })
            val items = try { JsonPaths.query((v[0] as JsonbValue).json, v[1] as JsonPathValue, vars, false) } catch (e: PgException) {
                if (e.sqlState == SqlState.UNDEFINED_OBJECT) throw e          // a PASSING variable the path names but the call does not give
                return@BCall behaviour(onError, errorDefault, if (op == "EXISTS") 'F' else 'N', e)
            }
            fun failed(code: String, message: String) = behaviour(onError, errorDefault, if (op == "EXISTS") 'F' else 'N', PgException(code, message))
            when (op) {
                "EXISTS" -> items.isNotEmpty().let { b -> if (resultType === Bool) b else BCast.convert(b, Bool, resultType, true, session) }
                "VALUE" -> when {
                    items.isEmpty() -> behaviour(onEmpty, emptyDefault, 'N', null)
                    items.size > 1 -> failed("22034", "JSON path expression in JSON_VALUE must return single scalar item")
                    items[0] is Json.Obj || items[0] is Json.Arr -> failed("2203F", "JSON path expression in JSON_VALUE must return single scalar item")
                    else -> when (val x = items[0]) {
                        Json.Null -> if (resultType === Jsonb) jv(Json.Null) else null
                        else -> try {
                            if (resultType === Jsonb) jv(x) else if (resultType === JsonType) jb(x)
                            else if (x is Json.Bool && TypeSupport.isTextLike(resultType)) (if (x.value) "t" else "f")          // the boolean's own output, not the word
                            else if (x is Json.Bool && resultType === Bool) x.value
                            else {
                                val text = when (x) { is Json.Str -> x.value; is Json.Num -> x.text; is Json.Bool -> x.value.toString(); else -> "" }
                                if (resultType === Text) text else BCast.convert(text, Text, resultType, true, session)
                            }
                        } catch (e: PgException) { behaviour(onError, errorDefault, 'N', e) }
                    }
                }
                else -> {
                    if (items.isEmpty()) return@BCall behaviour(onEmpty, emptyDefault, 'N', null)
                    val j: Json = when (wrapper) {
                        'U' -> Json.Arr(items)
                        'C' -> if (items.size == 1) items[0] else Json.Arr(items)
                        else -> if (items.size > 1) return@BCall failed("22034", "JSON path expression in JSON_QUERY should return singleton item without wrapper") else items[0]
                    }
                    if (omitQuotes && j is Json.Str && (resultType === Jsonb || resultType === JsonType)) return@BCall failed("22023", "cannot omit the quotes of a string that is returned as json")
                    try { jsonResult(j) } catch (e: PgException) { behaviour(onError, errorDefault, 'N', e) }
                }
            }
        }
    }

    /** An element of `json_array` and `json_object` as text: json and jsonb values keep their own text, anything else is written with ", " between the items. */
    private fun elementText(v: Any?, type: PgType, session: Session): String = when {
        v == null -> "null"
        type === JsonType -> v as String
        type === Jsonb -> (v as JsonbValue).text
        else -> compactText(spaced(toJson(v, type, session)))
    }
    private fun spaced(j: Json): Json = when (j) { is Json.Arr -> Json.Arr(j.elements.map(::spaced)); is Json.Obj -> Json.Obj(j.fields.mapValues { spaced(it.value) }); else -> j }

    /** The SQL/JSON constructors and predicates, which the parser hands over as calls named `lethe_json_<kind>_<flags>` (A: ABSENT ON NULL, N: NULL ON NULL, J: json, B: jsonb, U: unique keys). */
    private fun sqlJson(a: Analyzer, name: String, args: List<Bound>): Bound? {
        val parts = name.split('_')
        fun typed(): List<PgType> = args.map { if (it.type === UnknownType) Text else it.type }
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name does not exist")
        return when {
            parts[1] == "is" -> {
                val kind = parts[3]
                val arg = args[0].let { if (it.type === UnknownType) a.coerce(it, Text) else it }
                if (!(TypeSupport.isTextLike(arg.type) || isJson(arg.type))) throw PgException(SqlState.DATATYPE_MISMATCH, "cannot use type ${TypeSupport.display(arg.type)} in IS JSON predicate")
                val unique = parts.getOrNull(4) == "U"
                BCall(Bool, listOf(arg), true, name) { v, _ ->
                    val j: Json? = if (v[0] is JsonbValue) (v[0] as JsonbValue).json else try { JsonReader.parse(v[0] as String) } catch (e: JsonReader.JsonException) { null }
                    (when (kind) { "OBJECT" -> j is Json.Obj; "ARRAY" -> j is Json.Arr; "SCALAR" -> j != null && j !is Json.Obj && j !is Json.Arr; else -> j != null }) &&
                        !(unique && v[0] is String && JsonReader.hasDuplicateKeys(v[0] as String))
                }
            }
            parts[2] == "array" -> {
                val absent = parts[3] == "A"; val jsonb = parts[4] == "B"; val ts = typed()
                BCall(if (jsonb) Jsonb else if (parts[4] == "T") Text else JsonType, args.mapIndexed { i, b -> a.coerce(b, ts[i]) }, false, name) { v, c ->
                    val keep = v.indices.filter { !(absent && v[it] == null) }
                    if (jsonb) jv(Json.Arr(keep.map { toJson(v[it], ts[it], c.env.session) }))
                    else keep.joinToString(", ", "[", "]") { elementText(v[it], ts[it], c.env.session) } }
            }
            parts[2] == "object" -> {
                val absent = parts[3] == "A"; val jsonb = parts[4] == "B"; val unique = parts[5] == "U"; val ts = typed()
                BCall(if (jsonb) Jsonb else if (parts[4] == "T") Text else JsonType, args.mapIndexed { i, b -> a.coerce(b, ts[i]) }, false, name) { v, c ->
                    val seen = HashSet<String>(); val pairs = ArrayList<Pair<String, Int>>()
                    for (i in v.indices step 2) {
                        val key = v[i] ?: throw PgException("22004", "null value not allowed for object key")
                        if (absent && v[i + 1] == null) continue
                        val k = asText(toJson(key, ts[i], c.env.session)) ?: ""
                        if (unique && !seen.add(k)) throw PgException("22030", "duplicate JSON object key value")
                        pairs += k to (i + 1)
                    }
                    if (jsonb) jv(Json.Obj(LinkedHashMap<String, Json>().also { m -> for ((k, i) in pairs) m[k] = toJson(v[i], ts[i], c.env.session) }))
                    else pairs.joinToString(", ", "{", "}") { (k, i) -> jb(Json.Str(k)) + " : " + elementText(v[i], ts[i], c.env.session) } }
            }
            parts[2] == "scalar" -> { val t = typed()[0]; BCall(JsonType, listOf(a.coerce(args[0], t)), true, name) { v, c -> if (t === JsonType || t === Jsonb) elementText(v[0], t, c.env.session) else compactText(toJson(v[0], t, c.env.session)) } }
            parts[2] == "parse" || parts[2] == "serialize" -> {
                val arg = args[0].let { if (it.type === UnknownType) a.coerce(it, Text) else it }
                if (!(TypeSupport.isTextLike(arg.type) || isJson(arg.type))) throw PgException(SqlState.DATATYPE_MISMATCH, "cannot use type ${TypeSupport.display(arg.type)} in JSON ${parts[2].uppercase()}()")
                val parse = parts[2] == "parse"; val unique = parts.getOrNull(3) == "U"
                BCall(if (parse) JsonType else Text, listOf(arg), true, name) { v, _ ->
                    val s = if (v[0] is JsonbValue) (v[0] as JsonbValue).text else v[0] as String
                    if (parse) JsonType.validate(s)
                    if (unique && JsonReader.hasDuplicateKeys(s)) throw PgException("22030", "duplicate JSON object key value")
                    s }
            }
            else -> noFn()
        }
    }

    // ---- functions ----
    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist").also { it.hint = "No function matches the given name and argument types. You might need to add explicit type casts." }
        fun arity(vararg n: Int) { if (args.size !in n) noFn() }
        val jsonResult = if (name.startsWith("json_") || name == "to_json" || name == "row_to_json") JsonType else Jsonb
        fun jOut(j: Json): Any = if (jsonResult === JsonType) compactText(j) else jv(j)
        fun jsonArg(i: Int): Bound = if (isJson(args[i].type)) args[i] else if (args[i].type === UnknownType) a.coerce(args[i], Jsonb) else noFn()
        if (name.startsWith("lethe_json_") || name.startsWith("lethe_is_json_")) return sqlJson(a, name, args)
        if (name.startsWith("lethe_jf_")) return jsonFunction(a, name, args)
        return when (name) {
            "jsonb_path_exists", "jsonb_path_exists_tz", "jsonb_path_match", "jsonb_path_match_tz", "jsonb_path_query_array", "jsonb_path_query_array_tz", "jsonb_path_query_first", "jsonb_path_query_first_tz" -> {
                val base = name.removeSuffix("_tz")
                val bound = pathArguments(a, name, args)
                BCall(if (base == "jsonb_path_exists" || base == "jsonb_path_match") Bool else Jsonb, bound, true, name) { v, c ->
                    pathResult(base, parse(v[0]), v[1] as JsonPathValue, v.getOrNull(2)?.let { parse(it) }, v.getOrNull(3) as Boolean? ?: false, if (name.endsWith("_tz")) c.env.session.timeZone else null) }
            }
            "jsonb_typeof", "json_typeof" -> { arity(1); BCall(Text, listOf(jsonArg(0)), true, name) { v, _ -> when (parse(v[0])) { is Json.Obj -> "object"; is Json.Arr -> "array"; is Json.Str -> "string"; is Json.Num -> "number"; is Json.Bool -> "boolean"; Json.Null -> "null" } } }
            "jsonb_array_length", "json_array_length" -> { arity(1); BCall(Int4, listOf(jsonArg(0)), true, name) { v, _ -> (parse(v[0]) as? Json.Arr)?.elements?.size ?: throw PgException("22023", "cannot get array length of a ${kind(parse(v[0]))}") } }
            "jsonb_pretty" -> { arity(1); BCall(Text, listOf(a.coerce(jsonArg(0), Jsonb)), true, name) { v, _ -> StringBuilder().also { pretty(parse(v[0]), 0, it) }.toString() } }
            "jsonb_strip_nulls", "json_strip_nulls" -> { arity(1); BCall(jsonResult, listOf(jsonArg(0)), true, name) { v, _ -> jOut(strip(parse(v[0]))) } }
            "jsonb_set" -> { arity(3, 4); BCall(Jsonb, listOf(jsonArg(0), a.coerce(args[1], ArrayType(Text)), jsonArg(2)) + (if (args.size == 4) listOf(a.coerce(args[3], Bool)) else emptyList()), true, name) { v, _ ->
                jv(setPath(parse(v[0]), path(v[1]!!), 0, parse(v[2]), v.getOrNull(3) as Boolean? ?: true, false, false)) } }
            "jsonb_insert" -> { arity(3, 4); BCall(Jsonb, listOf(jsonArg(0), a.coerce(args[1], ArrayType(Text)), jsonArg(2)) + (if (args.size == 4) listOf(a.coerce(args[3], Bool)) else emptyList()), true, name) { v, _ ->
                jv(setPath(parse(v[0]), path(v[1]!!), 0, parse(v[2]), true, true, v.getOrNull(3) as Boolean? ?: false)) } }
            "jsonb_extract_path", "json_extract_path" -> { if (args.isEmpty()) noFn(); BCall(jsonResult, listOf(jsonArg(0)) + args.drop(1).map { a.coerce(it, Text) }, true, name) { v, _ -> atPath(parse(v[0]), v.drop(1).map { it as String })?.let(::jOut) } }
            "jsonb_extract_path_text", "json_extract_path_text" -> { if (args.isEmpty()) noFn(); BCall(Text, listOf(jsonArg(0)) + args.drop(1).map { a.coerce(it, Text) }, true, name) { v, _ -> asText(atPath(parse(v[0]), v.drop(1).map { it as String })) } }
            "row_to_json" -> {
                arity(1, 2)
                if (args[0].type !is RecordType) noFn()
                BCall(JsonType, listOf(args[0]) + (if (args.size == 2) listOf(a.coerce(args[1], Bool)) else emptyList()), true, name) { v, c ->
                    val obj = toJson(v[0], args[0].type, c.env.session) as Json.Obj
                    if (v.getOrNull(1) == true) obj.fields.entries.joinToString(",\n ", "{", "}") { (k, x) -> jb(Json.Str(k)) + ":" + compact(x) } else compact(obj)
                }
            }
            "array_to_json" -> {
                arity(1, 2)
                if (args[0].type !is ArrayType) noFn()
                BCall(JsonType, listOf(args[0]) + (if (args.size == 2) listOf(a.coerce(args[1], Bool)) else emptyList()), true, name) { v, c ->
                    val pretty = v.getOrNull(1) == true
                    arrayJson(v[0] as List<*>, (args[0].type as ArrayType).element, c.env.session, pretty)
                }
            }
            "to_jsonb", "to_json" -> { arity(1); val t = args[0].type.let { if (it === UnknownType) Text else it }; BCall(jsonResult, listOf(a.coerce(args[0], t)), true, name) { v, c -> if (jsonResult === JsonType && t is ArrayType) arrayJson(v[0] as List<*>, t.element, c.env.session, false) else jOut(toJson(v[0], t, c.env.session)) } }
            "jsonb_object", "json_object" -> {
                arity(1, 2)
                val texts = args.map { a.coerce(it, ArrayType(Text)) }
                BCall(jsonResult, texts, true, name) { v, _ ->
                    val m = LinkedHashMap<String, Json>()
                    fun put(k: Any?, x: Any?) { m[(k ?: throw PgException("22004", "null value not allowed for object key")) as String] = if (x == null) Json.Null else Json.Str(x as String) }
                    val first = v[0] as List<*>
                    if (args.size == 2) {
                        val vals = v[1] as List<*>
                        if (first.size != vals.size) throw PgException("22023", "mismatched array dimensions")
                        for (i in first.indices) put(first[i], vals[i])
                    } else {
                        val dims = ArrayValues.dims(first)
                        if (dims.size > 2) throw PgException("22023", "wrong number of array subscripts")
                        if (dims.size == 2) { if (dims[1] != 2) throw PgException("22023", "wrong number of array subscripts"); for (i in 0 until dims[0]) put(first[2 * i], first[2 * i + 1]) }
                        else { if (first.size % 2 != 0) throw PgException("22023", "array must have even number of elements"); for (i in first.indices step 2) put(first[i], first[i + 1]) }
                    }
                    jOut(Json.Obj(m)) }
            }
            "jsonb_set_lax" -> { arity(3, 5)
                val extra = args.drop(3).mapIndexed { i, b -> if (i == 0) a.coerce(b, Bool) else a.coerce(b, Text) }
                BCall(Jsonb, listOf(jsonArg(0), a.coerce(args[1], ArrayType(Text)), a.coerce(args[2], Jsonb)) + extra, false, name) { v, _ ->
                    if (v[0] == null || v[1] == null) return@BCall null
                    val create = v.getOrNull(3) as Boolean? ?: true; val treat = v.getOrNull(4) as String? ?: "use_json_null"
                    if (v.size > 3 && (v[3] == null || (v.size > 4 && v[4] == null))) return@BCall null
                    val target = parse(v[0]); val p = path(v[1]!!)
                    if (v[2] != null) return@BCall jv(setPath(target, p, 0, parse(v[2]), create, false, false))
                    when (treat) {
                        "raise_exception" -> throw PgException("22004", "JSON value must not be null").also { it.detail = "Exception was raised because null_value_treatment is \"raise_exception\"."; it.hint = "To avoid, either change the null_value_treatment argument or ensure that an SQL NULL is not passed." }
                        "use_json_null" -> jv(setPath(target, p, 0, Json.Null, create, false, false))
                        "delete_key" -> jv(deletePath(target, p, 0) ?: target)
                        "return_target" -> v[0]
                        else -> throw PgException("22023", "null_value_treatment must be \"delete_key\", \"return_target\", \"use_json_null\", or \"raise_exception\"").also { it.hint = "Valid values are ..." }
                    } } }
            "jsonb_concat" -> { arity(2); BCall(Jsonb, listOf(jsonArg(0), jsonArg(1)), true, name) { v, _ -> jv(concat(parse(v[0]), parse(v[1]))) } }
            "jsonb_build_object", "json_build_object" -> {
                if (args.size % 2 != 0) throw PgException("22023", "argument list must have even number of elements").also { it.hint = "The arguments of $name() must consist of alternating keys and values." }
                val ts = args.map { if (it.type === UnknownType) Text else it.type }
                BCall(jsonResult, args.mapIndexed { i, b -> a.coerce(b, ts[i]) }, false, name) { v, c ->
                    val m = LinkedHashMap<String, Json>()
                    for (i in v.indices step 2) { val k = v[i] ?: throw PgException("22004", "argument ${i + 1}: key must not be null"); m[asText(toJson(k, ts[i], c.env.session)) ?: ""] = toJson(v[i + 1], ts[i + 1], c.env.session) }
                    jOut(Json.Obj(m)) }
            }
            "jsonb_build_array", "json_build_array" -> {
                val ts = args.map { if (it.type === UnknownType) Text else it.type }
                BCall(jsonResult, args.mapIndexed { i, b -> a.coerce(b, ts[i]) }, false, name) { v, c -> jOut(Json.Arr(v.indices.map { toJson(v[it], ts[it], c.env.session) })) }
            }
            else -> null
        }
    }

    /** `array_to_json`: no spaces; with `pretty` every element of the outermost level after the first starts on a new line. */
    private fun arrayJson(items: List<*>, element: PgType, session: Session, pretty: Boolean): String {
        val dims = ArrayValues.dims(items)
        if (dims.isEmpty() || !pretty) return compact(ArrayValues.nest<Json>(items, { Json.Arr(it).asSql() }) { toJson(it, element, session) })
        val top = (ArrayValues.nest<Json>(items, { Json.Arr(it).asSql() }) { toJson(it, element, session) } as Json.Arr).elements
        return top.joinToString(",\n ", "[", "]") { compact(it) }
    }

    private fun compact(j: Json): String = when (j) {
        is Json.Obj -> j.fields.entries.joinToString(",", "{", "}") { (k, v) -> jb(Json.Str(k)) + ":" + compact(v) }
        is Json.Arr -> j.elements.joinToString(",", "[", "]") { compact(it) }
        else -> jb(j)
    }

    private fun kind(j: Json) = when (j) { is Json.Obj -> "object"; is Json.Arr -> "array"; is Json.Str -> "scalar"; is Json.Num -> "scalar"; is Json.Bool -> "scalar"; Json.Null -> "scalar" }

    /** `json` output keeps no key order guarantee beyond insertion; separators follow `json_build_object` (", " and " : "). */
    fun jsonText(j: Json): String = compactText(j)
    /** One element of `json_agg` as the server prints it: json and jsonb values as they are, others compact. */
    fun jsonElementText(v: Any?, type: PgType, session: Session): String = when {
        v == null -> "null"
        type === JsonType || type === Jsonb -> type.format(v, session)
        else -> compactText(toJson(v, type, session))
    }

    internal fun compactText(j: Json): String = when (j) {
        is Json.Obj -> if (j.sql) compact(j) else j.fields.entries.joinToString(", ", "{", "}") { (k, v) -> jb(Json.Str(k)) + " : " + compactText(v) }
        is Json.Arr -> if (j.sql) compact(j) else j.elements.joinToString(", ", "[", "]") { compactText(it) }
        else -> jb(j)
    }

    /** The elements of a set-returning jsonb function, or null if [name] is not one. */
    fun setFunction(name: String): ((Json) -> List<Any?>)? = when (name) {
        "jsonb_array_elements", "json_array_elements" -> { j -> (j as? Json.Arr)?.elements?.map { e -> if (name.startsWith("json_")) compactText(e) else jv(e) } ?: throw PgException("22023", "cannot extract elements from a ${kind(j)}") }
        "jsonb_array_elements_text", "json_array_elements_text" -> { j -> (j as? Json.Arr)?.elements?.map { asText(it) } ?: throw PgException("22023", "cannot extract elements from a ${kind(j)}") }
        "jsonb_object_keys", "json_object_keys" -> { j -> (j as? Json.Obj)?.let { o -> parse(jb(o)).let { (it as Json.Obj).fields.keys.toList() } } ?: throw PgException("22023", "cannot call $name on a ${kind(j)}") }
        else -> null
    }
    val srfNames = setOf("jsonb_array_elements", "json_array_elements", "jsonb_array_elements_text", "json_array_elements_text", "jsonb_object_keys", "json_object_keys", "jsonb_path_query", "jsonb_path_query_tz")
    val eachNames = setOf("jsonb_each", "json_each", "jsonb_each_text", "json_each_text")
    /** `jsonb_each` and friends: (key, value) rows, for FROM. */
    fun each(name: String, j: Json): List<Array<Any?>> {
        val o = j as? Json.Obj ?: throw PgException("22023", "cannot call $name on a ${kind(j)}")
        val entries = if (name.startsWith("jsonb")) (parse(jb(o)) as Json.Obj).fields.entries else o.fields.entries
        return entries.map { (k, v) -> arrayOf<Any?>(k, if (name.endsWith("_text")) asText(v) else if (name.startsWith("jsonb")) jv(v) else compactText(v)) }
    }
    fun eachValueType(name: String): PgType = if (name.endsWith("_text")) Text else if (name.startsWith("jsonb")) Jsonb else JsonType
    fun setFunctionType(name: String): PgType = if (name.endsWith("_text") || name.endsWith("_keys")) Text else if (name.startsWith("json_")) JsonType else Jsonb
}
