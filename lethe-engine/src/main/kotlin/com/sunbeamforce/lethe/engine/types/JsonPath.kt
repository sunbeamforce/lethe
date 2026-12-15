// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.engine.Arithmetic
import com.sunbeamforce.lethe.engine.PostgresVersion
import com.sunbeamforce.lethe.engine.Regex as PgRegex
import com.sunbeamforce.lethe.sql.Json
import java.math.BigDecimal
import java.math.RoundingMode

/** A parsed SQL/JSON path expression. Accessors hold the expression they apply to ([base]), so `$.a[0]` is `Index(Key(Root, a), 0)`. */
internal sealed class JP {
    object Root : JP()
    object Current : JP()
    object Last : JP()
    data class Var(val name: String) : JP()
    data class Lit(val value: Json) : JP()
    data class Key(val base: JP, val name: String) : JP()
    data class WildKey(val base: JP) : JP()
    data class Index(val base: JP, val subs: List<Pair<JP, JP?>>) : JP()
    data class WildIndex(val base: JP) : JP()
    /** `.**` with the levels it may reach; [LAST] stands for `last`. */
    data class Recursive(val base: JP, val lo: Int, val hi: Int, val bounded: Boolean) : JP()
    data class Method(val base: JP, val name: String, val args: List<JP>) : JP()
    data class Filter(val base: JP, val pred: JP) : JP()
    data class Unary(val minus: Boolean, val arg: JP) : JP()
    data class Bin(val op: String, val l: JP, val r: JP) : JP()
    data class Not(val arg: JP) : JP()
    data class IsUnknown(val arg: JP) : JP()
    data class Like(val arg: JP, val pattern: String, val flags: String?) : JP()
    data class Starts(val arg: JP, val prefix: JP) : JP()
    data class Exists(val arg: JP) : JP()
    companion object { const val LAST = Int.MAX_VALUE }
}

/** A `jsonpath` value: the expression, whether it is `lax` (the default) and the text PostgreSQL prints for it. */
internal class JsonPathValue(val root: JP, val lax: Boolean, val text: String) : Comparable<JsonPathValue> {
    override fun toString() = text
    override fun compareTo(other: JsonPathValue) = text.compareTo(other.text)
    override fun equals(other: Any?) = other is JsonPathValue && text == other.text
    override fun hashCode() = text.hashCode()
}

internal object JsonPathType : PgType(4072, "jsonpath", -1) {
    override fun parse(input: String, session: Session): Any = JsonPaths.compile(input)
    override fun format(value: Any, session: Session) = (value as JsonPathValue).text
    /** `jsonpath_send`: a version byte (1) followed by the text form. */
    override fun encode(value: Any): ByteArray = byteArrayOf(1) + (value as JsonPathValue).text.toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = JsonPaths.compile(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
}

internal object JsonPaths {
    private class Tok(val kind: Char, val text: String, val pos: Int)       // kinds: n number, s string, i identifier, $ root or variable, @ current, o operator, e end
    private class Syntax(val near: String?) : RuntimeException(null, null, false, false)
    /** An error of the evaluation that `silent` suppresses and a filter turns into "unknown". */
    private class JpErr(val code: String, message: String) : RuntimeException(message, null, false, false)

    private val methodNames = setOf("type", "size", "double", "ceiling", "floor", "abs", "datetime", "keyvalue")
    private val methodNames17 = setOf("bigint", "boolean", "date", "decimal", "integer", "number", "string", "time", "time_tz", "timestamp", "timestamp_tz")

    // ---- parsing ----------------------------------------------------------------------------------------------------------------

    fun compile(input: String): JsonPathValue {
        val (root, lax) = try { Parser(input).top() } catch (e: Syntax) {
            throw PgException(SqlState.SYNTAX_ERROR, if (e.near == null) "syntax error at end of jsonpath input" else "syntax error at or near \"${e.near}\" of jsonpath input")
        }
        val sb = StringBuilder(); if (!lax) sb.append("strict ")
        print(root, sb, true)
        return JsonPathValue(root, lax, sb.toString())
    }

    private class Parser(val src: String) {
        val toks = ArrayList<Tok>(); var p = 0
        var subscripts = 0; var filters = 0
        init { lex() }

        fun fail(t: Tok = toks[p]): Nothing = throw Syntax(if (t.kind == 'e') null else src.substring(t.pos, minOf(src.length, t.pos + maxOf(1, t.text.length))).let { if (t.kind == 's') src.substring(t.pos).takeWhile { it != ' ' }.take(1) else t.text })
        fun peek() = toks[p]
        fun next() = toks[p++]
        fun isOp(s: String) = peek().kind == 'o' && peek().text == s
        fun isWord(s: String) = peek().kind == 'i' && peek().text.equals(s, ignoreCase = true)
        fun acceptOp(s: String): Boolean = if (isOp(s)) { p++; true } else false
        fun expectOp(s: String) { if (!acceptOp(s)) fail() }

        fun lex() {
            var i = 0
            val identStart = { c: Char -> c.isLetter() || c == '_' || c.code >= 0x80 }
            val identPart = { c: Char -> c.isLetterOrDigit() || c == '_' || c == '$' || c.code >= 0x80 }
            while (i < src.length) {
                val c = src[i]
                when {
                    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' -> i++
                    c == '/' && src.startsWith("/*", i) -> { val e = src.indexOf("*/", i + 2); if (e < 0) throw PgException(SqlState.SYNTAX_ERROR, "unexpected end of comment at end of jsonpath input"); i = e + 2 }
                    c == '"' -> { val (s, e) = string(i); toks += Tok('s', s, i); i = e }
                    c.isDigit() || (c == '.' && i + 1 < src.length && src[i + 1].isDigit()) -> { val (s, e) = number(i); toks += Tok('n', s, i); i = e }
                    c == '$' -> {
                        if (i + 1 < src.length && src[i + 1] == '"') { val (s, e) = string(i + 1); toks += Tok('$', s, i); i = e }
                        else { var e = i + 1; while (e < src.length && identPart(src[e])) e++; toks += Tok('$', src.substring(i + 1, e), i); i = e }
                    }
                    c == '@' -> { toks += Tok('@', "@", i); i++ }
                    identStart(c) -> { var e = i + 1; while (e < src.length && identPart(src[e])) e++; toks += Tok('i', src.substring(i, e), i); i = e }
                    else -> {
                        val two = if (i + 1 < src.length) src.substring(i, i + 2) else ""
                        val op = when {
                            two in setOf("&&", "||", "==", "!=", "<>", "<=", ">=", "**") -> two
                            c in "<>!+-*/%()[]{},.?" -> c.toString()
                            else -> throw PgException(SqlState.SYNTAX_ERROR, "syntax error at or near \"$c\" of jsonpath input")
                        }
                        toks += Tok('o', op, i); i += op.length
                    }
                }
            }
            toks += Tok('e', "", src.length)
        }

        fun string(start: Int): Pair<String, Int> {
            val sb = StringBuilder(); var i = start + 1
            while (true) {
                if (i >= src.length) throw PgException(SqlState.SYNTAX_ERROR, "unexpected end of quoted string at end of jsonpath input")
                val c = src[i]
                if (c == '"') return sb.toString() to i + 1
                if (c != '\\') { sb.append(c); i++; continue }
                i++; if (i >= src.length) throw PgException(SqlState.SYNTAX_ERROR, "unexpected end after backslash at end of jsonpath input")
                when (val e = src[i]) {
                    'b' -> sb.append('\b'); 'f' -> sb.append('\u000c'); 'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t'); 'v' -> sb.append('\u000b')
                    'u' -> { val h = if (i + 1 < src.length && src[i + 1] == '{') src.substring(i + 2, src.indexOf('}', i).also { if (it < 0) throw PgException(SqlState.SYNTAX_ERROR, "invalid Unicode escape sequence at end of jsonpath input") }) else src.substring(i + 1, minOf(src.length, i + 5))
                        val cp = h.toIntOrNull(16) ?: throw PgException(SqlState.SYNTAX_ERROR, "invalid Unicode escape sequence at end of jsonpath input")
                        sb.appendCodePoint(cp); i += if (src[i + 1] == '{') h.length + 2 else 4 }
                    'x' -> { val h = src.substring(i + 1, minOf(src.length, i + 3)); sb.append((h.toIntOrNull(16) ?: throw PgException(SqlState.SYNTAX_ERROR, "invalid hexadecimal character sequence at end of jsonpath input")).toChar()); i += 2 }
                    else -> sb.append(e)
                }
                i++
            }
        }

        fun number(start: Int): Pair<String, Int> {
            val m = Regex("0[xX][0-9a-fA-F]+|0[oO][0-7]+|0[bB][01]+|(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?").matchAt(src, start)!!
            var e = m.range.last + 1
            if (e < src.length && (src[e].isLetter() || src[e] == '_')) throw PgException(SqlState.SYNTAX_ERROR, "trailing junk after numeric literal at or near \"${src.substring(start, minOf(src.length, e + 1))}\" of jsonpath input")
            val t = m.value
            val v = when { t.length > 2 && (t[1] == 'x' || t[1] == 'X') -> java.math.BigInteger(t.substring(2), 16).toString()
                t.length > 2 && (t[1] == 'o' || t[1] == 'O') -> java.math.BigInteger(t.substring(2), 8).toString()
                t.length > 2 && (t[1] == 'b' || t[1] == 'B') -> java.math.BigInteger(t.substring(2), 2).toString()
                else -> BigDecimal(t.let { if (it.endsWith(".")) it + "0" else if (it.startsWith(".")) "0$it" else it }).toPlainString() }
            return v to e
        }

        fun top(): Pair<JP, Boolean> {
            var lax = true
            if (isWord("strict")) { p++; lax = false } else if (isWord("lax")) p++
            val n = or()
            if (peek().kind != 'e') fail()
            return n to lax
        }

        fun isPred(n: JP) = n is JP.Not || n is JP.IsUnknown || n is JP.Like || n is JP.Starts || n is JP.Exists || (n is JP.Bin && n.op in predOps)
        fun need(n: JP, pred: Boolean, at: Tok): JP { if (isPred(n) != pred) fail(at); return n }

        fun or(): JP {
            var l = and()
            while (isOp("||")) { val at = next(); need(l, true, at); l = JP.Bin("||", l, need(and(), true, peek())) }
            return l
        }
        fun and(): JP {
            var l = cmp()
            while (isOp("&&")) { val at = next(); need(l, true, at); l = JP.Bin("&&", l, need(cmp(), true, peek())) }
            return l
        }
        fun cmp(): JP {
            if (isOp("!")) {
                val at = next()
                if (!(isOp("(") || isWord("exists"))) fail()
                return JP.Not(need(primaryOrParen(), true, at))
            }
            val l = add()
            val t = peek()
            if (t.kind == 'o' && t.text in setOf("==", "!=", "<>", "<", "<=", ">", ">=")) {
                p++; need(l, false, t); val r = add(); need(r, false, peek())
                return JP.Bin(if (t.text == "<>") "!=" else t.text, l, r)
            }
            if (isWord("like_regex")) {
                p++; need(l, false, t)
                val pat = next(); if (pat.kind != 's') fail(pat)
                var flags: String? = null
                if (isWord("flag")) { p++; val f = next(); if (f.kind != 's') fail(f); flags = f.text
                    for (ch in f.text) if (ch !in "iqsmx") throw PgException(SqlState.SYNTAX_ERROR, "unrecognized flag character \"$ch\" in LIKE_REGEX predicate") }
                if (flags == null || 'q' !in flags) try { PgRegex.pattern(pat.text, flags?.contains('i') == true) } catch (e: PgException) { throw PgException(e.sqlState, e.message ?: "invalid regular expression") }
                return JP.Like(l, pat.text, flags)
            }
            if (isWord("starts")) {
                p++; need(l, false, t); if (!isWord("with")) fail(); p++
                val a = next()
                val prefix = when (a.kind) { 's' -> JP.Lit(Json.Str(a.text)); '$' -> JP.Var(a.text); else -> fail(a) }
                return JP.Starts(l, prefix)
            }
            return l
        }
        fun add(): JP {
            var l = mul()
            while (isOp("+") || isOp("-")) { val t = next(); need(l, false, t); l = JP.Bin(t.text, l, need(mul(), false, peek())) }
            return l
        }
        fun mul(): JP {
            var l = unary()
            while (isOp("*") || isOp("/") || isOp("%")) { val t = next(); need(l, false, t); l = JP.Bin(t.text, l, need(unary(), false, peek())) }
            return l
        }
        fun unary(): JP {
            if (isOp("+") || isOp("-")) { val t = next(); return JP.Unary(t.text == "-", need(unary(), false, t)) }
            return postfix(primaryOrParen())
        }

        /** A primary expression; a parenthesised one may be an expression or a predicate, and a predicate may be followed by `is unknown`. */
        fun primaryOrParen(): JP {
            val t = peek()
            if (t.kind == 'o' && t.text == "(") {
                p++; val inner = or(); expectOp(")")
                if (isWord("is")) { p++; if (!isWord("unknown")) fail(); p++; return JP.IsUnknown(need(inner, true, t)) }
                return inner
            }
            if (t.kind == 'i' && t.text.equals("exists", true) && toks[p + 1].let { it.kind == 'o' && it.text == "(" }) {
                p += 2; val arg = or(); expectOp(")"); need(arg, false, t); return JP.Exists(arg)
            }
            p++
            return when (t.kind) {
                'n' -> JP.Lit(Json.Num(t.text))
                's' -> JP.Lit(Json.Str(t.text))
                '$' -> if (t.text.isEmpty() && src.getOrNull(t.pos + 1) != '"') JP.Root else JP.Var(t.text)
                '@' -> { if (filters == 0) throw PgException(SqlState.SYNTAX_ERROR, "@ is not allowed in root expressions"); JP.Current }
                'i' -> when (t.text.lowercase()) {
                    "last" -> { if (subscripts == 0) throw PgException(SqlState.SYNTAX_ERROR, "LAST is allowed only in array subscripts"); JP.Last }
                    else -> when (t.text) { "true" -> JP.Lit(Json.Bool(true)); "false" -> JP.Lit(Json.Bool(false)); "null" -> JP.Lit(Json.Null); else -> { p--; fail() } }          // these three are case sensitive
                }
                else -> { p--; fail() }
            }
        }

        fun postfix(start: JP): JP {
            var n = start
            while (true) {
                val t = peek()
                if (t.kind != 'o') return n
                when (t.text) {
                    "." -> {
                        p++
                        val k = next()
                        when {
                            k.kind == 'o' && k.text == "*" -> n = JP.WildKey(n)
                            k.kind == 'o' && k.text == "**" -> n = recursive(n)
                            k.kind == 's' -> n = JP.Key(n, k.text)
                            k.kind == 'i' -> {
                                val name = k.text.lowercase()
                                if (isOp("(") && (name in methodNames || (name in methodNames17 && PostgresVersion.default.isAtLeast17))) { p++; n = JP.Method(n, name, methodArgs(name)) }
                                else n = JP.Key(n, k.text)
                            }
                            else -> fail(k)
                        }
                    }
                    "[" -> {
                        p++
                        if (isOp("*")) { p++; expectOp("]"); n = JP.WildIndex(n) }
                        else {
                            subscripts++
                            val subs = ArrayList<Pair<JP, JP?>>()
                            do { val from = add(); if (isPred(from)) fail(); var to: JP? = null; if (isWord("to")) { p++; to = add(); if (isPred(to)) fail() }; subs += from to to } while (acceptOp(","))
                            subscripts--
                            expectOp("]"); n = JP.Index(n, subs)
                        }
                    }
                    "?" -> {
                        p++; expectOp("("); filters++; val pred = or(); filters--; expectOp(")"); need(pred, true, peek()); n = JP.Filter(n, pred)
                    }
                    else -> return n
                }
            }
        }

        fun recursive(base: JP): JP {
            if (!isOp("{")) return JP.Recursive(base, 0, JP.LAST, false)
            p++
            fun level(): Int { val t = next(); return if (t.kind == 'n') t.text.toIntOrNull() ?: fail(t) else if (t.kind == 'i' && t.text.equals("last", true)) JP.LAST else fail(t) }
            val lo = level(); var hi = lo
            if (isWord("to")) { p++; hi = level() }
            expectOp("}")
            return JP.Recursive(base, lo, hi, true)
        }

        fun methodArgs(name: String): List<JP> {
            val args = ArrayList<JP>()
            if (!isOp(")")) do {
                val t = next()
                args += when {
                    name == "datetime" && t.kind == 's' -> JP.Lit(Json.Str(t.text))
                    t.kind == 'n' -> JP.Lit(Json.Num(t.text))
                    else -> fail(t)
                }
            } while (acceptOp(","))
            expectOp(")")
            return args
        }
    }

    private val predOps = setOf("==", "!=", "<", "<=", ">", ">=", "&&", "||")

    // ---- printing (PostgreSQL's normal form) --------------------------------------------------------------------------------

    private fun priority(n: JP): Int = when (n) {
        is JP.Bin -> when (n.op) { "||" -> 0; "&&" -> 1; "+", "-" -> 3; "*", "/", "%" -> 4; else -> 2 }
        is JP.Like, is JP.Starts -> 2
        is JP.Unary -> 5
        else -> 6
    }
    /** The priority of the item an expression starts with: accessors print after what they apply to. */
    private fun firstPriority(n: JP): Int = when (n) {
        is JP.Key -> firstPriority(n.base); is JP.WildKey -> firstPriority(n.base); is JP.Index -> firstPriority(n.base); is JP.WildIndex -> firstPriority(n.base)
        is JP.Recursive -> firstPriority(n.base); is JP.Method -> firstPriority(n.base); is JP.Filter -> firstPriority(n.base)
        else -> priority(n)
    }
    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) when (c) { '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t"); '\b' -> sb.append("\\b"); '\u000c' -> sb.append("\\f")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c) }
        sb.append('"')
    }
    private fun level(v: Int) = if (v == JP.LAST) "last" else v.toString()

    private fun print(n: JP, sb: StringBuilder, brackets: Boolean) {
        fun operand(x: JP, parent: JP) = print(x, sb, firstPriority(x) <= priority(parent))
        when (n) {
            JP.Root -> sb.append('$'); JP.Current -> sb.append('@'); JP.Last -> sb.append("last")
            is JP.Var -> { sb.append('$'); quote(n.name, sb) }
            is JP.Lit -> when (val v = n.value) { is Json.Str -> quote(v.value, sb); is Json.Num -> sb.append(v.text); is Json.Bool -> sb.append(v.value); else -> sb.append("null") }
            is JP.Key -> { print(n.base, sb, brackets); sb.append('.'); quote(n.name, sb) }
            is JP.WildKey -> { print(n.base, sb, brackets); sb.append(".*") }
            is JP.WildIndex -> { print(n.base, sb, brackets); sb.append("[*]") }
            is JP.Index -> { print(n.base, sb, brackets); sb.append('[')
                n.subs.forEachIndexed { i, (from, to) -> if (i > 0) sb.append(','); print(from, sb, false); if (to != null) { sb.append(" to "); print(to, sb, false) } }
                sb.append(']') }
            is JP.Recursive -> { print(n.base, sb, brackets); sb.append(".**")
                if (n.bounded) { sb.append('{'); if (n.lo == n.hi) sb.append(level(n.lo)) else sb.append(level(n.lo)).append(" to ").append(level(n.hi)); sb.append('}') } }
            is JP.Method -> { print(n.base, sb, brackets); sb.append('.').append(n.name).append('(')
                n.args.forEachIndexed { i, a -> if (i > 0) sb.append(','); print(a, sb, false) }; sb.append(')') }
            is JP.Filter -> { print(n.base, sb, brackets); sb.append("?("); print(n.pred, sb, false); sb.append(')') }
            is JP.Unary -> { if (brackets) sb.append('('); sb.append(if (n.minus) '-' else '+'); operand(n.arg, n); if (brackets) sb.append(')') }
            is JP.Bin -> { if (brackets) sb.append('('); operand(n.l, n); sb.append(' ').append(n.op).append(' '); operand(n.r, n); if (brackets) sb.append(')') }
            is JP.Not -> { sb.append("!("); print(n.arg, sb, false); sb.append(')') }
            is JP.IsUnknown -> { sb.append('('); print(n.arg, sb, false); sb.append(") is unknown") }
            is JP.Exists -> { sb.append("exists ("); print(n.arg, sb, false); sb.append(')') }
            is JP.Like -> { if (brackets) sb.append('('); operand(n.arg, n); sb.append(" like_regex "); quote(n.pattern, sb); if (n.flags != null) { sb.append(" flag "); quote(n.flags, sb) }; if (brackets) sb.append(')') }
            is JP.Starts -> { if (brackets) sb.append('('); operand(n.arg, n); sb.append(" starts with "); print(n.prefix, sb, false); if (brackets) sb.append(')') }
        }
    }

    // ---- evaluation ---------------------------------------------------------------------------------------------------------------

    private fun kindOf(j: Json) = when (j) { is Json.Obj -> "object"; is Json.Arr -> "array"; is Json.Str -> "string"; is Json.Num -> "number"; is Json.Bool -> "boolean"; Json.Null -> "null" }
    private fun num(j: Json) = BigDecimal((j as Json.Num).text)
    private fun numJson(d: BigDecimal) = Json.Num(d.toPlainString())

    /** A date or time value made by `.datetime()`: it prints as the JSON string PostgreSQL writes and compares as what it is. [kind]: `d` date, `t` time, `T` time with time zone, `s` timestamp, `S` timestamp with time zone. */
    private class Dt(val kind: Char, val date: java.time.LocalDate?, val time: java.time.LocalTime?, val offset: java.time.ZoneOffset?) {
        val typeName: String get() = when (kind) { 'd' -> "date"; 't' -> "time without time zone"; 'T' -> "time with time zone"; 's' -> "timestamp without time zone"; else -> "timestamp with time zone" }
        val short: String get() = when (kind) { 'd' -> "date"; 't' -> "time"; 'T' -> "timetz"; 's' -> "timestamp"; else -> "timestamptz" }
        private fun timeText(): String {
            val t = time!!; val sb = StringBuilder("%02d:%02d:%02d".format(t.hour, t.minute, t.second))
            val micros = t.nano / 1000
            if (micros != 0) sb.append('.').append("%06d".format(micros).trimEnd('0'))
            return sb.toString()
        }
        private fun offsetText(): String { val s = offset!!.totalSeconds; val a = Math.abs(s); return (if (s < 0) "-" else "+") + "%02d:%02d".format(a / 3600, a / 60 % 60) }
        fun text(): String = when (kind) { 'd' -> date.toString(); 't' -> timeText(); 'T' -> timeText() + offsetText(); 's' -> date.toString() + "T" + timeText(); else -> date.toString() + "T" + timeText() + offsetText() }
        fun instant(): java.time.OffsetDateTime = java.time.OffsetDateTime.of(date!!, time!!, offset!!)
        companion object {
            private val TIME = "(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,6}))?"
            private val ZONE = "(?:\\s*(?:(Z)|([+-])(\\d{2})(?::(\\d{2}))?))?"
            private val DATE_ONLY = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})")
            private val TIME_ONLY = Regex(TIME + ZONE)
            private val TIMESTAMP = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})[ T]" + TIME + ZONE)
            /** The formats `.datetime()` tries without a template (ISO dates, times and timestamps with an optional zone), or null when none fits. */
            fun parse(s: String): Dt? {
                val v = s.trim()
                if (v.endsWith("Z") && PostgresVersion.default.major < 17) return null          // 17 added the Z suffix
                try {
                    DATE_ONLY.matchEntire(v)?.let { m -> return Dt('d', java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()), null, null) }
                    TIME_ONLY.matchEntire(v)?.let { m -> val t = time(m.groupValues, 1); val off = offset(m.groupValues, 5); return if (off == null) Dt('t', null, t, null) else Dt('T', null, t, off) }
                    TIMESTAMP.matchEntire(v)?.let { m -> val d = java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()); val t = time(m.groupValues, 4); val off = offset(m.groupValues, 8)
                        return if (off == null) Dt('s', d, t, null) else Dt('S', d, t, off) }
                } catch (e: java.time.DateTimeException) { throw JpErr("22031", "datetime format is not recognized: \"$s\"") }
                return null
            }
            private fun time(g: List<String>, i: Int): java.time.LocalTime = java.time.LocalTime.of(g[i].toInt(), g[i + 1].toInt(), g[i + 2].toInt(), if (g[i + 3].isEmpty()) 0 else g[i + 3].padEnd(9, '0').toInt())
            private fun offset(g: List<String>, i: Int): java.time.ZoneOffset? {
                if (g[i] == "Z") return java.time.ZoneOffset.UTC
                if (g[i + 1].isEmpty()) return null
                val sign = if (g[i + 1] == "-") -1 else 1
                return java.time.ZoneOffset.ofTotalSeconds(sign * (g[i + 2].toInt() * 3600 + (if (g[i + 3].isEmpty()) 0 else g[i + 3].toInt() * 60)))
            }
        }
    }

    private class Ev(val root: Json, val vars: Json?, val lax: Boolean, val zone: java.time.ZoneId? = null) {
        var last = 0
        /** The strings `.datetime()` made, by identity: they are values of a date or time type, not text. */
        private val dts = java.util.IdentityHashMap<Json, Dt>()

        fun unwrap(items: List<Json>): List<Json> = if (!lax) items else items.flatMap { if (it is Json.Arr) it.elements else listOf(it) }
        /** Structural errors (a member of a non-object, an index out of range) are ignored in lax mode, and also in what follows a `.**` in strict mode. */
        private var ignoreStructural = false
        private fun lenient(base: JP): Boolean = lax || ignoreStructural || chainHasRecursive(base)
        private fun chainHasRecursive(n: JP): Boolean = when (n) {
            is JP.Recursive -> true
            is JP.Key -> chainHasRecursive(n.base); is JP.WildKey -> chainHasRecursive(n.base); is JP.Index -> chainHasRecursive(n.base); is JP.WildIndex -> chainHasRecursive(n.base)
            is JP.Method -> chainHasRecursive(n.base); is JP.Filter -> chainHasRecursive(n.base)
            else -> false
        }

        fun seq(n: JP, cur: Json?): List<Json> = when (n) {
            JP.Root -> listOf(root)
            JP.Current -> listOf(cur!!)
            JP.Last -> listOf(Json.Num(last.toString()))
            is JP.Lit -> listOf(n.value)
            is JP.Var -> listOf(variable(n.name))
            is JP.Key -> seq(n.base, cur).flatMap { member(it, n.name, lenient(n.base)) }
            is JP.WildKey -> seq(n.base, cur).flatMap { wildMembers(it, lenient(n.base)) }
            is JP.Index -> seq(n.base, cur).flatMap { index(it, n, cur, lenient(n.base)) }
            is JP.WildIndex -> seq(n.base, cur).flatMap { x -> if (x is Json.Arr) x.elements else if (lenient(n.base)) listOf(x) else throw JpErr("22039", "jsonpath wildcard array accessor can only be applied to an array") }
            is JP.Recursive -> seq(n.base, cur).flatMap { x -> val out = ArrayList<Json>(); descend(x, 0, n, out); out }
            is JP.Method -> method(n, seq(n.base, cur))
            is JP.Filter -> seq(n.base, cur).flatMap { x -> (if (lax && x is Json.Arr) x.elements else listOf(x)).filter { pred(n.pred, it) == true } }
            is JP.Unary -> unwrap(seq(n.arg, cur)).map { x -> if (x !is Json.Num) throw JpErr("2203B", "operand of unary jsonpath operator ${if (n.minus) "-" else "+"} is not a numeric value"); if (n.minus) numJson(num(x).negate()) else x }
            is JP.Bin -> if (n.op in predOps) listOf(pred(n, cur ?: Json.Null).let { if (it == null) Json.Null else Json.Bool(it) }) else listOf(arith(n, cur))
            is JP.Not, is JP.IsUnknown, is JP.Like, is JP.Starts, is JP.Exists -> listOf(pred(n, cur ?: Json.Null).let { if (it == null) Json.Null else Json.Bool(it) })
        }

        // `cur` is the item `@` stands for: the filter that runs the predicate sets it by passing the item
        fun pred(n: JP, cur: Json): Boolean? = when (n) {
            is JP.Bin -> when (n.op) {
                "&&" -> { val l = pred(n.l, cur); if (l == false) false else { val r = pred(n.r, cur); if (r == false) false else if (l == true && r == true) true else null } }
                "||" -> { val l = pred(n.l, cur); if (l == true) true else { val r = pred(n.r, cur); if (r == true) true else if (l == false && r == false) false else null } }
                else -> try { compare(n, cur) } catch (e: JpErr) { null }
            }
            is JP.Not -> pred(n.arg, cur)?.not()
            is JP.IsUnknown -> pred(n.arg, cur) == null
            is JP.Exists -> try { seq(n.arg, cur).isNotEmpty() } catch (e: JpErr) { null }
            is JP.Like -> try { like(n, cur) } catch (e: JpErr) { null }
            is JP.Starts -> try { starts(n, cur) } catch (e: JpErr) { null }
            else -> throw JpErr("42601", "not a predicate")
        }

        private fun variable(name: String): Json {
            val o = vars as? Json.Obj
            return o?.fields?.get(name) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "could not find jsonpath variable \"$name\"")
        }

        private fun member(x: Json, key: String, soft: Boolean): List<Json> = when {
            x is Json.Obj -> x.fields[key]?.let { listOf(it) } ?: if (soft) emptyList() else throw JpErr("2203A", "JSON object does not contain key \"$key\"")
            x is Json.Arr && lax -> x.elements.flatMap { e -> if (e is Json.Obj) e.fields[key]?.let { listOf(it) } ?: emptyList() else emptyList() }
            soft -> emptyList()
            else -> throw JpErr("2203A", "jsonpath member accessor can only be applied to an object")
        }

        private fun wildMembers(x: Json, soft: Boolean): List<Json> = when {
            x is Json.Obj -> x.fields.values.toList()
            x is Json.Arr && lax -> x.elements.flatMap { e -> if (e is Json.Obj) e.fields.values.toList() else emptyList() }
            soft -> emptyList()
            else -> throw JpErr("2203C", "jsonpath wildcard member accessor can only be applied to an object")
        }

        private fun index(x: Json, n: JP.Index, cur: Json?, soft: Boolean): List<Json> {
            val arr: List<Json> = if (x is Json.Arr) x.elements else if (soft) listOf(x) else throw JpErr("22039", "jsonpath array accessor can only be applied to an array")
            val saved = last; last = arr.size - 1
            try {
                val out = ArrayList<Json>()
                for ((fromE, toE) in n.subs) {
                    fun at(e: JP): Int {
                        val v = seq(e, cur).let { if (it.size != 1 || it[0] !is Json.Num) throw JpErr("22033", "jsonpath array subscript is not a single numeric value") else it[0] }
                        val t = num(v).setScale(0, RoundingMode.DOWN)
                        return if (t.abs() > BigDecimal(Int.MAX_VALUE)) throw JpErr("22033", "jsonpath array subscript is out of integer range") else t.toInt()
                    }
                    var from = at(fromE); var to = if (toE != null) at(toE) else from
                    if (!soft && (from < 0 || from > to || to >= arr.size)) throw JpErr("22033", "jsonpath array subscript is out of bounds")
                    if (from < 0) from = 0; if (to >= arr.size) to = arr.size - 1
                    for (i in from..to) out += arr[i]
                }
                return out
            } finally { last = saved }
        }

        private fun descend(x: Json, depth: Int, n: JP.Recursive, out: MutableList<Json>) {
            val hi = if (n.hi == JP.LAST) Int.MAX_VALUE else n.hi
            val lo = if (n.lo == JP.LAST) Int.MAX_VALUE else n.lo
            val leavesOnly = n.lo == JP.LAST && n.hi == JP.LAST          // `.**{last}`: the items that hold no other items, at any depth
            if (leavesOnly) { if (x !is Json.Obj && x !is Json.Arr) out += x }
            else if (depth >= lo && depth <= hi) out += x
            if (depth >= hi) return
            when (x) { is Json.Obj -> x.fields.values.forEach { descend(it, depth + 1, n, out) }; is Json.Arr -> x.elements.forEach { descend(it, depth + 1, n, out) }; else -> {} }
        }

        private fun arith(n: JP.Bin, cur: Json?): Json {
            fun operand(e: JP, side: String): BigDecimal {
                val v = unwrap(seq(e, cur))
                if (v.size != 1 || v[0] !is Json.Num) throw JpErr("22038", "$side operand of jsonpath operator ${n.op} is not a single numeric value")
                return num(v[0])
            }
            val l = operand(n.l, "left"); val r = operand(n.r, "right")
            return numJson(when (n.op) {
                "+" -> l.add(r); "-" -> l.subtract(r); "*" -> l.multiply(r)
                "/" -> (Arithmetic.numDiv(PgNumeric.Finite(l), PgNumeric.Finite(r)) as PgNumeric.Finite).value.let { if (r.signum() == 0) throw JpErr("22012", "division by zero") else it }
                else -> if (r.signum() == 0) throw JpErr("22012", "division by zero") else (Arithmetic.numMod(PgNumeric.Finite(l), PgNumeric.Finite(r)) as PgNumeric.Finite).value
            })
        }

        private fun compare(n: JP.Bin, cur: Json): Boolean? {
            val ls = unwrap(seq(n.l, cur)); val rs = unwrap(seq(n.r, cur))
            var found = false; var error = false
            for (l in ls) for (r in rs) {
                val res = compareItems(n.op, l, r)
                if (res == null) { if (!lax) return null; error = true }
                else if (res) { if (lax) return true; found = true }
            }
            return if (found) true else if (error) null else false
        }

        private fun compareItems(op: String, a: Json, b: Json): Boolean? {
            val da = dts[a]; val db = dts[b]
            if (da != null || db != null) return if (da == null || db == null) null else compareDt(op, da, db)
            if (a::class != b::class && !(a is Json.Bool && b is Json.Bool)) {
                if (a == Json.Null || b == Json.Null) return op == "!="
                return null
            }
            val c: Int = when (a) {
                Json.Null -> 0
                is Json.Bool -> a.value.compareTo((b as Json.Bool).value)
                is Json.Num -> num(a).compareTo(num(b))
                is Json.Str -> if (op == "==" || op == "!=") (if (a.value == (b as Json.Str).value) 0 else 1) else TypeSupport.compareCodePoints(a.value, (b as Json.Str).value)
                else -> return null
            }
            return when (op) { "==" -> c == 0; "!=" -> c != 0; "<" -> c < 0; "<=" -> c <= 0; ">" -> c > 0; else -> c >= 0 }
        }

        private fun like(n: JP.Like, cur: Json): Boolean? {
            val flags = n.flags ?: ""
            val items = unwrap(seq(n.arg, cur))
            var unknown = false
            val pattern = if ('q' in flags) java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(n.pattern), regexFlags(flags))
                else try { java.util.regex.Pattern.compile(n.pattern, regexFlags(flags)) } catch (e: java.util.regex.PatternSyntaxException) { throw PgException("2201B", "invalid regular expression: ${e.description}") }
            for (x in items) { if (x !is Json.Str) { unknown = true; continue }; if (pattern.matcher(x.value).find()) return true }
            return if (unknown) null else false
        }
        private fun regexFlags(f: String): Int { var r = 0; if ('i' in f) r = r or java.util.regex.Pattern.CASE_INSENSITIVE; if ('s' in f) r = r or java.util.regex.Pattern.DOTALL; if ('m' in f) r = r or java.util.regex.Pattern.MULTILINE; if ('x' in f) r = r or java.util.regex.Pattern.COMMENTS; return r }

        /** `.date()`, `.time()`, `.time_tz()`, `.timestamp()` and `.timestamp_tz()`: [dt] as the named type, rounded to [precision] digits of seconds; the conversions that depend on the time zone are for the `_tz` functions. */
        private fun convert(method: String, dt: Dt, text: String, precision: Int?): Dt {
            val target = when (method) { "date" -> 'd'; "time" -> 't'; "time_tz" -> 'T'; "timestamp" -> 's'; else -> 'S' }
            fun names(c: Char) = when (c) { 'd' -> "date"; 't' -> "time"; 'T' -> "timetz"; 's' -> "timestamp"; else -> "timestamptz" }
            fun needZone(): Nothing = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot convert value from ${dt.short} to ${names(target)} without time zone usage").also { it.hint = "Use *_tz() function for time zone support." }
            fun notRecognized(): Nothing = throw JpErr("22031", "${method.substringBefore('_')} format is not recognized: \"$text\"")
            fun rounded(t: java.time.LocalTime?): java.time.LocalTime? {
                if (t == null || precision == null) return t
                if (precision !in 0..6) throw JpErr("22023", "time precision must be between 0 and 6")
                val unit = 1_000_000_000L / Math.pow(10.0, precision.toDouble()).toLong()
                val nanos = t.toNanoOfDay(); val r = (nanos + unit / 2) / unit * unit
                return java.time.LocalTime.ofNanoOfDay(Math.min(r, 86_399_999_999_999L).let { if (r >= 86_400_000_000_000L) 86_399_999_999_000L else it })
            }
            return when (target) {
                'd' -> when (dt.kind) { 'd' -> dt; 's' -> Dt('d', dt.date, null, null); 'S' -> { val z = zone ?: needZone(); Dt('d', dt.instant().atZoneSameInstant(z).toLocalDate(), null, null) }; else -> notRecognized() }
                't' -> when (dt.kind) { 't' -> Dt('t', null, rounded(dt.time), null); 's' -> Dt('t', null, rounded(dt.time), null)
                    'T' -> { if (zone == null) needZone(); Dt('t', null, rounded(dt.time), null) }
                    'S' -> { val z = zone ?: needZone(); Dt('t', null, rounded(dt.instant().atZoneSameInstant(z).toLocalTime()), null) }; else -> notRecognized() }
                'T' -> when (dt.kind) { 'T' -> Dt('T', null, rounded(dt.time), dt.offset)
                    't' -> { val z = zone ?: needZone(); Dt('T', null, rounded(dt.time), z.rules.getOffset(java.time.Instant.now())) }
                    'S' -> Dt('T', null, rounded(dt.time), dt.offset)
                    's' -> { val z = zone ?: needZone(); Dt('T', null, rounded(dt.time), z.rules.getOffset(dt.date!!.atTime(dt.time!!))) }; else -> notRecognized() }
                's' -> when (dt.kind) { 's' -> Dt('s', dt.date, rounded(dt.time), null); 'd' -> Dt('s', dt.date, java.time.LocalTime.MIDNIGHT, null)
                    'S' -> { val z = zone ?: needZone(); val l = dt.instant().atZoneSameInstant(z).toLocalDateTime(); Dt('s', l.toLocalDate(), rounded(l.toLocalTime()), null) }; else -> notRecognized() }
                else -> when (dt.kind) { 'S' -> Dt('S', dt.date, rounded(dt.time), dt.offset)
                    's' -> { val z = zone ?: needZone(); Dt('S', dt.date, rounded(dt.time), z.rules.getOffset(dt.date!!.atTime(dt.time!!))) }
                    'd' -> { val z = zone ?: needZone(); Dt('S', dt.date, java.time.LocalTime.MIDNIGHT, z.rules.getOffset(dt.date!!.atStartOfDay())) }; else -> notRecognized() }
            }
        }

        /** Two date or time values: of one type they compare directly; a date and a timestamp compare as timestamps; types that need the session time zone to be compared do so only in the `_tz` functions. */
        private fun compareDt(op: String, x: Dt, y: Dt): Boolean? {
            fun needZone(): Nothing = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot convert value from ${x.short} to ${y.short} without time zone usage").also { it.hint = "Use *_tz() function for time zone support." }
            val c: Int = when {
                x.kind == y.kind -> when (x.kind) {
                    'd' -> x.date!!.compareTo(y.date)
                    't' -> x.time!!.compareTo(y.time)
                    'T' -> x.time!!.toNanoOfDay().minus(x.offset!!.totalSeconds * 1_000_000_000L).compareTo(y.time!!.toNanoOfDay() - y.offset!!.totalSeconds * 1_000_000_000L)
                    's' -> x.date!!.atTime(x.time!!).compareTo(y.date!!.atTime(y.time!!))
                    else -> x.instant().toInstant().compareTo(y.instant().toInstant())
                }
                setOf(x.kind, y.kind) == setOf('d', 's') -> (x.date!!.atTime(x.time ?: java.time.LocalTime.MIDNIGHT)).compareTo(y.date!!.atTime(y.time ?: java.time.LocalTime.MIDNIGHT))
                x.kind in "dsS" && y.kind in "dsS" -> {          // date or timestamp with a timestamp with time zone: needs the zone
                    val z = zone ?: needZone()
                    fun inst(d: Dt) = if (d.kind == 'S') d.instant().toInstant() else d.date!!.atTime(d.time ?: java.time.LocalTime.MIDNIGHT).atZone(z).toInstant()
                    inst(x).compareTo(inst(y))
                }
                x.kind in "tT" && y.kind in "tT" -> if (zone == null) needZone() else throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "comparing time and time with time zone is not supported yet")
                else -> return null          // a date and a time cannot be compared
            }
            return when (op) { "==" -> c == 0; "!=" -> c != 0; "<" -> c < 0; "<=" -> c <= 0; ">" -> c > 0; else -> c >= 0 }
        }

        private fun starts(n: JP.Starts, cur: Json): Boolean? {
            val prefix = seq(n.prefix, cur).singleOrNull()
            if (prefix !is Json.Str) return null
            var unknown = false
            for (x in unwrap(seq(n.arg, cur))) { if (x !is Json.Str) { unknown = true; continue }; if (x.value.startsWith(prefix.value)) return true }
            return if (unknown) null else false
        }

        private fun method(n: JP.Method, items: List<Json>): List<Json> {
            fun refuse(): Nothing = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "jsonpath item method .${n.name}() is not supported yet")
            fun onNumbers(f: (BigDecimal) -> BigDecimal) = unwrap(items).map { x -> if (x !is Json.Num) throw JpErr("22036", "jsonpath item method .${n.name}() can only be applied to a numeric value") else numJson(f(num(x))) }
            return when (n.name) {
                "type" -> items.map { Json.Str(dts[it]?.typeName ?: kindOf(it)) }
                "date", "time", "time_tz", "timestamp", "timestamp_tz" -> {
                    val precision = n.args.firstOrNull()?.let { ((it as JP.Lit).value as Json.Num).text.toInt() }
                    unwrap(items).map { x ->
                        if (x !is Json.Str) throw JpErr("22031", "jsonpath item method .${n.name}() can only be applied to a string")
                        val dt = dts[x] ?: Dt.parse(x.value) ?: throw JpErr("22031", "${n.name.substringBefore('_')} format is not recognized: \"${x.value}\"")
                        val out = convert(n.name, dt, x.value, precision)
                        Json.Str(out.text()).also { dts[it] = out }
                    }
                }
                "datetime" -> {
                    if (n.args.isNotEmpty()) refuse()          // a template is not supported yet
                    unwrap(items).map { x ->
                        if (x !is Json.Str || dts.containsKey(x)) throw JpErr("22031", "jsonpath item method .datetime() can only be applied to a string")
                        val dt = Dt.parse(x.value) ?: throw JpErr("22031", "datetime format is not recognized: \"${x.value}\"")
                        Json.Str(dt.text()).also { dts[it] = dt }
                    }
                }
                "size" -> items.map { x -> if (x is Json.Arr) Json.Num(x.elements.size.toString()) else if (lax) Json.Num("1") else throw JpErr("22039", "jsonpath item method .size() can only be applied to an array") }
                "ceiling" -> onNumbers { it.setScale(0, RoundingMode.CEILING) }
                "floor" -> onNumbers { it.setScale(0, RoundingMode.FLOOR) }
                "abs" -> onNumbers { it.abs() }
                "double" -> unwrap(items).map { x ->
                    val d = when (x) {
                        is Json.Num -> num(x).toDouble()
                        is Json.Str -> x.value.trim().toDoubleOrNull() ?: throw JpErr("22036", "argument \"${x.value}\" of jsonpath item method .double() is invalid for type double precision")
                        else -> throw JpErr("22036", "jsonpath item method .double() can only be applied to a string or numeric value")
                    }
                    if (d.isNaN() || d.isInfinite()) throw JpErr("22036", "NaN or Infinity is not allowed for jsonpath item method .double()")
                    numJson(BigDecimal(String.format(java.util.Locale.ROOT, "%.15g", d)).stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it })
                }
                "number", "bigint", "integer", "decimal" -> unwrap(items).map { x ->
                    val d = when (x) { is Json.Num -> num(x); is Json.Str -> x.value.trim().toBigDecimalOrNull() ?: throw JpErr("22036", "argument \"${x.value}\" of jsonpath item method .${n.name}() is invalid for type ${if (n.name == "number" || n.name == "decimal") "numeric" else n.name}")
                        else -> throw JpErr("22036", "jsonpath item method .${n.name}() can only be applied to a string or numeric value") }
                    when (n.name) {
                        "number" -> numJson(d)
                        "decimal" -> { val scale = n.args.getOrNull(1)?.let { ((it as JP.Lit).value as Json.Num).text.toInt() } ?: if (n.args.isNotEmpty()) 0 else null; numJson(if (scale != null) d.setScale(scale, RoundingMode.HALF_UP) else d) }
                        else -> { val r = d.setScale(0, RoundingMode.HALF_UP); val limit = if (n.name == "integer") BigDecimal(Int.MAX_VALUE) else BigDecimal(Long.MAX_VALUE)
                            if (r > limit || r < limit.negate().subtract(BigDecimal.ONE)) throw JpErr("22003", "argument \"${x.let { if (it is Json.Num) it.text else (it as Json.Str).value }}\" of jsonpath item method .${n.name}() is invalid for type ${n.name}"); numJson(r) }
                    }
                }
                "string" -> unwrap(items).map { x -> when (x) { is Json.Str -> Json.Str(x.value); is Json.Num -> Json.Str(x.text); is Json.Bool -> Json.Str(x.value.toString()); else -> throw JpErr("22036", "jsonpath item method .string() can only be applied to a boolean, string, numeric, or datetime value") } }
                "boolean" -> unwrap(items).map { x -> when (x) {
                    is Json.Bool -> x
                    is Json.Num -> Json.Bool(num(x).signum() != 0)
                    is Json.Str -> when (x.value.trim().lowercase()) { "t", "true", "yes", "on", "y", "1" -> Json.Bool(true); "f", "false", "no", "off", "n", "0" -> Json.Bool(false)
                        else -> throw JpErr("22036", "argument \"${x.value}\" of jsonpath item method .boolean() is invalid for type boolean") }
                    else -> throw JpErr("22036", "jsonpath item method .boolean() can only be applied to a boolean, string, or numeric value") } }
                "keyvalue" -> unwrap(items).flatMap { x ->
                    if (x !is Json.Obj) throw JpErr("2203C", "jsonpath item method .keyvalue() can only be applied to an object")
                    // `id` is the offset of the object inside the binary form of the document, which is only known here for the document itself (0)
                    if (x !== root) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "jsonpath item method .keyvalue() on an object inside the document is not supported yet (its id is a storage offset)")
                    x.fields.entries.map { (k, v) -> Json.Obj(linkedMapOf("id" to Json.Num("0"), "key" to Json.Str(k), "value" to v)) }
                }
                else -> refuse()          // datetime() and the date and time conversions
            }
        }
    }

    /**
     * The items [path] selects from [target]. Errors the language reports are raised as `PgException`s, or, when [silent], end the evaluation with [JsonPathFailed].
     */
    class JsonPathFailed : RuntimeException(null, null, false, false)

    fun query(target: Json, path: JsonPathValue, vars: Json?, silent: Boolean, zone: java.time.ZoneId? = null): List<Json> {
        if (vars != null && vars !is Json.Obj) throw PgException("22023", "\"vars\" argument is not an object").also { it.detail = "Jsonpath parameters should be encoded as key-value pairs of \"vars\" object." }
        val ev = Ev(target, vars, path.lax, zone)
        try { return ev.seq(path.root, null) }
        catch (e: JpErr) { if (silent) throw JsonPathFailed(); throw PgException(e.code, e.message ?: "jsonpath error") }
    }
}
