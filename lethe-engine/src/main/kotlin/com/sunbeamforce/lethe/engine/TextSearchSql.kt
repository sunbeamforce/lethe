// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.JsonReader

/** Text search operators and functions as SQL sees them. */
internal object TextSearchSql {
    private fun isTs(t: PgType) = t === TsVectorType || t === TsQueryType

    private fun noOp(op: String, l: PgType, r: PgType?): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l)} $op ${r?.let { TypeSupport.display(it) } ?: ""}".trimEnd()).also { it.hint = "No operator matches the given name and argument types. You might need to add explicit type casts." }

    private fun defaultConfig(c: EvalContext): String = TextSearch.config((c.env as EngineSession).settingsSnapshot()["default_text_search_config"] ?: "english")

    fun handlesBinary(op: String, l: PgType, r: PgType): Boolean = when (op) {
        "@@", "@@@" -> l !== Jsonb          // jsonb @@ jsonpath is the SQL/JSON predicate check
        "||" -> (l === TsVectorType || l === TsQueryType) || (r === TsVectorType || r === TsQueryType)
        "&&", "<->" -> l === TsQueryType || r === TsQueryType
        "@>", "<@" -> l === TsQueryType || r === TsQueryType
        else -> false
    }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound {
        val l = l0.type; val r = r0.type
        fun asQuery(b: Bound) = if (b.type === UnknownType || TypeSupport.isTextLike(b.type)) a.coerce(b, TsQueryType) else if (b.type === TsQueryType) b else noOp(op, l, r)
        fun asVector(b: Bound) = if (b.type === UnknownType) a.coerce(b, TsVectorType) else if (b.type === TsVectorType) b else noOp(op, l, r)
        return when (op) {
            "@@", "@@@" -> when {
                l === TsVectorType && (r === TsQueryType || r === UnknownType) -> BCall(Bool, listOf(l0, asQuery(r0)), true, op) { v, _ -> TextSearch.matches(v[0] as TsVectorValue, v[1] as TsQueryValue) }
                l === TsQueryType && (r === TsVectorType || r === UnknownType) -> BCall(Bool, listOf(l0, asVector(r0)), true, op) { v, _ -> TextSearch.matches(v[1] as TsVectorValue, v[0] as TsQueryValue) }
                (TypeSupport.isTextLike(l) || l === UnknownType) && r === TsQueryType -> BCall(Bool, listOf(a.coerce(l0, Text), r0), true, op) { v, c -> TextSearch.matches(TextSearch.toTsVector(defaultConfig(c), v[0] as String), v[1] as TsQueryValue) }
                (TypeSupport.isTextLike(l) || l === UnknownType) && (TypeSupport.isTextLike(r) || r === UnknownType) ->
                    BCall(Bool, listOf(a.coerce(l0, Text), a.coerce(r0, Text)), true, op) { v, c -> val cfg = defaultConfig(c); TextSearch.matches(TextSearch.toTsVector(cfg, v[0] as String), TextSearch.plainToTsQuery(cfg, v[1] as String)) }
                else -> noOp(op, l, r)
            }
            "||" -> when {
                (l === TsVectorType || l === UnknownType) && (r === TsVectorType || r === UnknownType) -> BCall(TsVectorType, listOf(asVector(l0), asVector(r0)), true, op) { v, _ -> concat(v[0] as TsVectorValue, v[1] as TsVectorValue) }
                (l === TsQueryType || l === UnknownType) && (r === TsQueryType || r === UnknownType) -> BCall(TsQueryType, listOf(asQuery(l0), asQuery(r0)), true, op) { v, _ -> queryOp(v[0] as TsQueryValue, v[1] as TsQueryValue) { x, y -> TsNode.Or(x, y) } }
                else -> noOp(op, l, r)
            }
            "&&" -> BCall(TsQueryType, listOf(asQuery(l0), asQuery(r0)), true, op) { v, _ -> queryOp(v[0] as TsQueryValue, v[1] as TsQueryValue) { x, y -> TsNode.And(x, y) } }
            "<->" -> BCall(TsQueryType, listOf(asQuery(l0), asQuery(r0)), true, op) { v, _ -> queryOp(v[0] as TsQueryValue, v[1] as TsQueryValue) { x, y -> TsNode.Phrase(x, y, 1) } }
            "@>" -> BCall(Bool, listOf(asQuery(l0), asQuery(r0)), true, op) { v, _ -> contains(v[0] as TsQueryValue, v[1] as TsQueryValue) }
            else -> BCall(Bool, listOf(asQuery(l0), asQuery(r0)), true, op) { v, _ -> contains(v[1] as TsQueryValue, v[0] as TsQueryValue) }
        }
    }

    fun unary(a: Analyzer, op: String, b: Bound): Bound? {
        if (op != "!!") return null
        val q = if (b.type === UnknownType || TypeSupport.isTextLike(b.type)) a.coerce(b, TsQueryType) else b
        if (q.type !== TsQueryType) return null
        return BCall(TsQueryType, listOf(q), true, op) { v, _ -> (v[0] as TsQueryValue).let { x -> TsQueryValue(x.root?.let { TsNode.Not(it) }) } }
    }

    private fun queryOp(x: TsQueryValue, y: TsQueryValue, f: (TsNode, TsNode) -> TsNode): TsQueryValue = TsQueryValue(if (x.root == null) y.root else if (y.root == null) x.root else f(x.root, y.root))

    /** `@>`: every operand of the right query occurs in the left one (the comparison PostgreSQL makes ignores the operators). */
    private fun contains(x: TsQueryValue, y: TsQueryValue): Boolean {
        fun vals(n: TsNode?): List<TsNode.Val> = when (n) { null -> emptyList(); is TsNode.Val -> listOf(n); is TsNode.Not -> vals(n.arg); is TsNode.And -> vals(n.left) + vals(n.right); is TsNode.Or -> vals(n.left) + vals(n.right); is TsNode.Phrase -> vals(n.left) + vals(n.right) }
        val have = vals(x.root); return vals(y.root).all { it in have }
    }

    /** `||` of tsvectors: the second one's positions move past the largest position of the first. */
    fun concat(x: TsVectorValue, y: TsVectorValue): TsVectorValue {
        val shift = x.lexemes.flatMap { it.positions }.maxOfOrNull { it.pos } ?: 0
        return TsVector.build(x.lexemes + y.lexemes.map { l -> TsLexeme(l.text, l.positions.map { TsPos(it.pos + shift, it.weight) }) })
    }

    /**
     * `jsonb_to_tsvector` and `json_to_tsvector`: the document's strings, numbers, booleans and keys named in [kinds] (`string`, `numeric`, `boolean`, `key`, or `all`) are read in document
     * order and joined like `||`, so word positions continue from one value to the next.
     */
    fun jsonToTsVector(config: String, documentText: String, kinds: Set<String>): TsVectorValue {
        val all = "all" in kinds
        val lexemes = ArrayList<TsLexeme>(); var cursor = 0
        fun add(text: String) {
            val (ls, used) = TextSearch.analyzeCounted(config, text)
            for ((l, p) in ls) lexemes += TsLexeme(l, listOf(TsPos(cursor + p)))
            cursor += used + (if (ls.isNotEmpty()) 1 else 0)          // a value that gave words leaves one position free before the next
        }
        fun walk(j: Json) {
            when (j) {
                is Json.Str -> if (all || "string" in kinds) add(j.value)
                is Json.Num -> if (all || "numeric" in kinds) add(j.text)
                is Json.Bool -> if (all || "boolean" in kinds) add(if (j.value) "true" else "false")
                is Json.Arr -> j.elements.forEach(::walk)
                is Json.Obj -> for ((k, v) in j.fields) { if (all || "key" in kinds) add(k); walk(v) }
                else -> {}
            }
        }
        walk(JsonReader.parse(documentText))
        return TsVector.build(lexemes)
    }

    private fun filterKinds(filter: String): Set<String> {
        val j = try { JsonReader.parse(filter) } catch (e: JsonReader.JsonException) { throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type json") }
        if (j !is Json.Arr && j !is Json.Str) throw PgException("22023", "wrong flag type, only arrays and scalars are allowed")
        return (if (j is Json.Arr) j.elements else listOf(j)).map { e ->
            val s = (e as? Json.Str)?.value ?: throw PgException("22023", "flag array element is not a string").also { it.hint = "Possible values are: \"string\", \"numeric\", \"boolean\", \"key\", and \"all\"." }
            if (s !in setOf("string", "numeric", "boolean", "key", "all")) throw PgException("22023", "wrong flag in flag array: \"$s\"").also { it.hint = "Possible values are: \"string\", \"numeric\", \"boolean\", \"key\", and \"all\"." }
            s
        }.toSet()
    }

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist").also { it.hint = "No function matches the given name and argument types. You might need to add explicit type casts." }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun text(i: Int) = a.coerce(args[i], Text)
        fun cfgArg(i: Int): Bound = (if (args[i].type === RegConfig) args[i] else a.coerce(args[i], RegConfig)).let { b -> BCall(RegConfig, listOf(b), true, "ts_config") { v, _ -> TextSearch.config(v[0] as String) } }          // the configuration a name stands for: one made by CREATE TEXT SEARCH CONFIGURATION runs as the one it copies
        fun vec(i: Int) = a.coerce(args[i], TsVectorType)
        fun qry(i: Int) = a.coerce(args[i], TsQueryType)
        return when (name) {
            "jsonb_to_tsvector", "json_to_tsvector" -> {
                if (args.size !in 2..3) noFn(name, args)
                val docType = if (name == "jsonb_to_tsvector") Jsonb else JsonType
                val withConfig = args.size == 3
                val di = if (withConfig) 1 else 0
                BCall(TsVectorType, (if (withConfig) listOf(cfgArg(0)) else emptyList()) + listOf(a.coerce(args[di], docType), a.coerce(args[di + 1], Jsonb)), false, name) { v, c ->
                    val doc = v[di]; val filter = v[di + 1]
                    if (doc == null || filter == null) null
                    else jsonToTsVector(if (withConfig) v[0] as String else defaultConfig(c), if (doc is JsonbValue) doc.text else doc as String, filterKinds((filter as JsonbValue).text))
                }
            }
            "to_tsvector", "to_tsquery", "plainto_tsquery", "phraseto_tsquery" -> {
                if (args.size !in 1..2) noFn(name, args)
                val di = args.size - 1
                if (name == "to_tsvector" && (args[di].type === Jsonb || args[di].type === JsonType)) {
                    // a json document: only its string values are indexed
                    val withCfg = args.size == 2
                    return BCall(TsVectorType, (if (withCfg) listOf(cfgArg(0)) else emptyList()) + listOf(args[di]), true, name) { v, c ->
                        val doc = v[di]
                        jsonToTsVector(if (withCfg) v[0] as String else defaultConfig(c), if (doc is JsonbValue) doc.text else doc as String, setOf("string"))
                    }
                }
                val withConfig = args.size == 2
                val make: (String, String) -> Any = when (name) {
                    "to_tsvector" -> TextSearch::toTsVector; "to_tsquery" -> TextSearch::toTsQuery; "plainto_tsquery" -> TextSearch::plainToTsQuery; else -> TextSearch::phraseToTsQuery
                }
                val resultType = if (name == "to_tsvector") TsVectorType else TsQueryType
                if (name == "to_tsvector" && args.last().type !== UnknownType && !TypeSupport.isTextLike(args.last().type) && args.last().type !== Jsonb && args.last().type !== JsonType) noFn(name, args)
                BCall(resultType, if (withConfig) listOf(cfgArg(0), text(1)) else listOf(text(0)), true, name) { v, c -> if (withConfig) make(v[0] as String, v[1] as String) else make(defaultConfig(c), v[0] as String) }
            }
            "strip" -> { if (args.size != 1) noFn(name, args); BCall(TsVectorType, listOf(vec(0)), true, name) { v, _ -> TsVectorValue((v[0] as TsVectorValue).lexemes.map { TsLexeme(it.text, emptyList()) }) } }
            "setweight" -> {
                if (args.size !in 2..3) noFn(name, args)
                BCall(TsVectorType, listOf(vec(0), a.coerce(args[1], CharType(1))) + (if (args.size == 3) listOf(a.coerce(args[2], TextArrayLike)) else emptyList()), true, name) { v, _ ->
                    val w = "DCBA".indexOf((v[1] as String).trim().uppercase().firstOrNull() ?: ' ').also { if (it < 0) throw PgException("22023", "unrecognized weight: \"${(v[1] as String).trim()}\"") }
                    val only = (v.getOrNull(2) as List<*>?)?.filterNotNull()?.map { it as String }          // NULL elements are ignored
                    TsVectorValue((v[0] as TsVectorValue).lexemes.map { l -> if (only != null && l.text !in only) l else TsLexeme(l.text, l.positions.map { TsPos(it.pos, w) }) })
                }
            }
            "numnode" -> { if (args.size != 1) noFn(name, args); BCall(Int4, listOf(qry(0)), true, name) { v, _ -> nodes((v[0] as TsQueryValue).root) } }
            "tsvector_to_array" -> { if (args.size != 1) noFn(name, args); BCall(ArrayType(Text), listOf(vec(0)), true, name) { v, _ -> (v[0] as TsVectorValue).lexemes.map { it.text } } }
            "array_to_tsvector" -> { if (args.size != 1) noFn(name, args); BCall(TsVectorType, listOf(a.coerce(args[0], ArrayType(Text))), true, name) { v, _ -> TsVector.build((v[0] as List<*>).map { x -> TsLexeme(x as String? ?: throw PgException("22004", "lexeme array may not contain nulls"), emptyList()) }) } }
            "ts_headline" -> {
                // ([config,] document, query [, options])
                val hasConfig = args.size >= 3 && (args[0].type === RegConfig || (args[1].type !== TsQueryType && args[2].type === TsQueryType))
                val base = if (hasConfig) 1 else 0
                if (args.size - base !in 2..3) noFn(name, args)
                val parts = (if (hasConfig) listOf(cfgArg(0)) else emptyList()) + listOf(text(base), qry(base + 1)) + (if (args.size - base == 3) listOf(text(base + 2)) else emptyList())
                BCall(Text, parts, true, name) { v, c ->
                    val cfg = if (hasConfig) v[0] as String else defaultConfig(c)
                    TextHeadline.headline(cfg, v[base] as String, v[base + 1] as TsQueryValue, v.getOrNull(base + 2) as String?)
                }
            }
            "websearch_to_tsquery" -> {
                if (args.size !in 1..2) noFn(name, args)
                val withConfig = args.size == 2
                BCall(TsQueryType, if (withConfig) listOf(cfgArg(0), text(1)) else listOf(text(0)), true, name) { v, c -> if (withConfig) TextSearch.webSearchToTsQuery(v[0] as String, v[1] as String) else TextSearch.webSearchToTsQuery(defaultConfig(c), v[0] as String) }
            }
            "ts_delete" -> {
                if (args.size != 2) noFn(name, args)
                val arr = args[1].type is ArrayType
                BCall(TsVectorType, listOf(vec(0), if (arr) a.coerce(args[1], ArrayType(Text)) else text(1)), true, name) { v, _ ->
                    val drop = if (arr) (v[1] as List<*>).filterNotNull().map { it as String }.toSet() else setOf(v[1] as String)
                    TsVectorValue((v[0] as TsVectorValue).lexemes.filter { it.text !in drop })
                }
            }
            "ts_filter" -> {
                if (args.size != 2) noFn(name, args)
                BCall(TsVectorType, listOf(vec(0), a.coerce(args[1], ArrayType(CharType(1)))), true, name) { v, _ ->
                    val ws = (v[1] as List<*>).map { x -> "DCBA".indexOf(((x as String?) ?: throw PgException("22004", "weight array may not contain nulls")).trim().uppercase().firstOrNull() ?: ' ').also { if (it < 0) throw PgException("22023", "unrecognized weight: \"$x\"") } }.toSet()
                    TsVector.build((v[0] as TsVectorValue).lexemes.mapNotNull { l -> val ps = l.positions.filter { it.weight in ws }; if (ps.isEmpty()) null else TsLexeme(l.text, ps) })
                }
            }
            "get_current_ts_config" -> BCall(RegConfig, emptyList(), false, name) { _, c -> RegConfig.parse((c.env as EngineSession).settingsSnapshot()["default_text_search_config"] ?: "english", c.env.session) }
            "ts_rank", "ts_rank_cd" -> TextRank.call(a, name, args)
            else -> null
        }
    }

    private fun nodes(x: TsNode?): Int = when (x) { null -> 0; is TsNode.Val -> 1; is TsNode.Not -> 1 + nodes(x.arg); is TsNode.And -> 1 + nodes(x.left) + nodes(x.right); is TsNode.Or -> 1 + nodes(x.left) + nodes(x.right); is TsNode.Phrase -> 1 + nodes(x.left) + nodes(x.right) }

    /** `text[]` as an argument type (setweight's third argument). */
    private val TextArrayLike = ArrayType(Text)
}
