// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** Array, string, regular-expression and formatting functions that are plain calls on values (no catalog or session state beyond type output rules). */
internal object Library {
    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun numberText(v: Any, fmt: String): String = when (v) {
        is PgNumeric.Finite -> NumberFormat.format(v.value, false, fmt)
        is PgNumeric -> " "
        is Double -> if (v.isNaN() || v.isInfinite()) " " else NumberFormat.format(java.math.BigDecimal(v.toString()), false, fmt)
        is Float -> if (v.isNaN() || v.isInfinite()) " " else NumberFormat.format(java.math.BigDecimal(v.toString()), false, fmt)
        else -> NumberFormat.format(java.math.BigDecimal((v as Number).toLong()), false, fmt)
    }

    /** The rows of `regexp_matches`: one `text[]` per match (the groups, or the whole match), only the first match unless the flags have `g`. */
    fun regexpMatches(s: String, pattern: String, flags: String): List<Any?> {
        val m = Regex.pattern(pattern, 'i' in flags).matcher(s)
        val out = ArrayList<Any?>()
        while (m.find()) {
            out.add(if (m.groupCount() == 0) listOf<String?>(m.group()) else (1..m.groupCount()).map { m.group(it) })
            if ('g' !in flags) break
            if (m.end() == m.start() && m.end() >= s.length) break
        }
        return out
    }

    /** The pieces of `regexp_split_to_table` / `regexp_split_to_array`. */
    fun regexpSplit(s: String, pattern: String, flags: String): List<String?> {
        val m = Regex.pattern(pattern, 'i' in flags).matcher(s)
        val out = ArrayList<String?>(); var last = 0
        while (m.find()) { if (m.end() == m.start()) { if (m.start() >= s.length) break; if (m.start() == last) continue }; out += s.substring(last, m.start()); last = m.end() }
        out += s.substring(last); return out
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun text(i: Int) = a.coerce(args[i], Text)
        fun int(i: Int) = a.coerce(args[i], Int4)
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        fun arr(i: Int): ArrayType = args[i].type as? ArrayType ?: noFn(name, args)
        val textual = { i: Int -> TypeSupport.isTextLike(args[i].type) || args[i].type === UnknownType }
        return when (name) {
            // ---- arrays ----
            "cardinality" -> { arity(1); arr(0); BCall(Int4, listOf(args[0]), true, name) { v, _ -> (v[0] as List<*>).size } }
            "array_length", "array_upper" -> { arity(2); arr(0); BCall(Int4, listOf(args[0], int(1)), true, name) { v, _ -> val l = v[0] as List<*>; if (v[1] == 1 && l.isNotEmpty()) l.size else null } }
            "array_lower" -> { arity(2); arr(0); BCall(Int4, listOf(args[0], int(1)), true, name) { v, _ -> val l = v[0] as List<*>; if (v[1] == 1 && l.isNotEmpty()) 1 else null } }
            "array_append" -> { arity(2); val t = arr(0); BCall(t, listOf(args[0], a.coerce(args[1], t.element)), false, name) { v, _ -> ((v[0] as List<*>?) ?: emptyList<Any?>()) + listOf(v[1]) } }
            "array_prepend" -> { arity(2); val t = arr(1); BCall(t, listOf(a.coerce(args[0], t.element), args[1]), false, name) { v, _ -> listOf(v[0]) + ((v[1] as List<*>?) ?: emptyList<Any?>()) } }
            "array_cat" -> { arity(2); val t = arr(0); arr(1); BCall(t, listOf(args[0], args[1]), false, name) { v, _ -> ((v[0] as List<*>?) ?: emptyList<Any?>()) + ((v[1] as List<*>?) ?: emptyList<Any?>()) } }
            "array_remove" -> { arity(2); val t = arr(0); BCall(t, listOf(args[0], a.coerce(args[1], t.element)), false, name) { v, _ -> (v[0] as List<*>?)?.filter { e -> !(e == null && v[1] == null) && !(e != null && v[1] != null && TypeSupport.compare(e, v[1]!!) == 0) } } }
            "array_position" -> { arity(2); val t = arr(0); BCall(Int4, listOf(args[0], a.coerce(args[1], t.element)), false, name) { v, _ ->
                val l = v[0] as List<*>? ?: return@BCall null
                val i = l.indexOfFirst { e -> if (v[1] == null) e == null else e != null && TypeSupport.compare(e, v[1]!!) == 0 }
                if (i < 0) null else i + 1 } }
            "array_to_string" -> { arity(2, 3); val t = arr(0); BCall(Text, listOf(args[0], text(1)) + (if (args.size == 3) listOf(text(2)) else emptyList()), false, name) { v, c ->
                val l = v[0] as List<*>? ?: return@BCall null; val sep = v[1] as String? ?: return@BCall null; val nul = v.getOrNull(2) as String?
                l.mapNotNull { e -> if (e == null) nul else t.element.format(e, c.env.session) }.joinToString(sep) } }
            "string_to_array" -> { arity(2, 3); BCall(ArrayType(Text), listOf(text(0), text(1)) + (if (args.size == 3) listOf(text(2)) else emptyList()), false, name) { v, _ ->
                val s = v[0] as String? ?: return@BCall null; val sep = v[1] as String?; val nul = v.getOrNull(2) as String?
                val parts = when { s.isEmpty() -> emptyList(); sep == null -> s.codePoints().toArray().map { String(Character.toChars(it)) }; sep.isEmpty() -> listOf(s); else -> s.split(sep) }
                parts.map { if (nul != null && it == nul) null else it } } }
            // ---- strings ----
            "overlay" -> { arity(3, 4); BCall(Text, listOf(text(0), text(1), int(2)) + (if (args.size == 4) listOf(int(3)) else emptyList()), true, name) { v, _ ->
                val s = (v[0] as String).codePoints().toArray(); val r = v[1] as String; val from = v[2] as Int; val len = if (v.size > 3) v[3] as Int else r.codePointCount(0, r.length)
                if (len < 0) throw PgException("22011", "negative substring length not allowed")
                val head = String(s, 0, minOf(maxOf(from - 1, 0), s.size)); val tailStart = minOf(maxOf(from - 1 + len, 0).toLong(), s.size.toLong()).toInt()
                head + r + String(s, tailStart, s.size - tailStart) } }
            "translate" -> { arity(3); BCall(Text, listOf(text(0), text(1), text(2)), true, name) { v, _ ->
                val from = (v[1] as String).codePoints().toArray(); val to = (v[2] as String).codePoints().toArray(); val sb = StringBuilder()
                for (cp in (v[0] as String).codePoints().toArray()) { val i = from.indexOf(cp); if (i < 0) sb.appendCodePoint(cp) else if (i < to.size) sb.appendCodePoint(to[i]) }
                sb.toString() } }
            "starts_with" -> { arity(2); BCall(Bool, listOf(text(0), text(1)), true, name) { v, _ -> (v[0] as String).startsWith(v[1] as String) } }
            "ascii" -> { arity(1); BCall(Int4, listOf(text(0)), true, name) { v, _ -> (v[0] as String).let { if (it.isEmpty()) 0 else it.codePointAt(0) } } }
            "chr" -> { arity(1); BCall(Text, listOf(int(0)), true, name) { v, _ -> val c = v[0] as Int; if (c == 0) throw PgException("54000", "null character not permitted"); if (c < 0 || c > 0x10FFFF) throw PgException("54000", "requested character too large for encoding: $c"); String(Character.toChars(c)) } }
            "to_hex" -> { arity(1); val t = args[0].type; BCall(Text, listOf(if (t === Int8) args[0] else int(0)), true, name) { v, _ -> if (v[0] is Long) java.lang.Long.toHexString(v[0] as Long) else Integer.toHexString(v[0] as Int) } }
            "quote_ident" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> quoteIdent(v[0] as String) } }
            "quote_literal" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> quoteLiteral(v[0] as String) } }
            "quote_nullable" -> { arity(1); BCall(Text, listOf(text(0)), false, name) { v, _ -> (v[0] as String?)?.let(::quoteLiteral) ?: "NULL" } }
            "format" -> {
                if (args.isEmpty() || !textual(0)) noFn(name, args)
                val vals = args.drop(1).map { a.defaultType(it) }
                BCall(Text, listOf(text(0)) + vals, false, name) { v, c -> val f = v[0] as String? ?: return@BCall null; format(f, v.drop(1), vals.map { it.type }, c.env.session) }
            }
            // ---- date and time templates ----
            "to_char" -> {
                arity(2)
                val t = args[0].type
                if (t === Timestamp || t === Timestamptz || t === Date) BCall(Text, listOf(args[0], text(1)), true, name) { v, c -> formatTemporal(v[0]!!, t, v[1] as String, c.env.session) }
                else if (TypeSupport.isNumberLike(t)) BCall(Text, listOf(args[0], text(1)), true, name) { v, _ -> numberText(v[0]!!, v[1] as String) }
                else if (t === Interval) BCall(Text, listOf(args[0], text(1)), true, name) { v, _ -> DateFormat.formatInterval(v[0] as PgInterval, v[1] as String) }
                else noFn(name, args)
            }
            "to_number" -> { arity(2); BCall(NumericType.UNCONSTRAINED, listOf(text(0), text(1)), true, name) { v, _ -> PgNumeric.Finite(NumberFormat.parseNumber(v[0] as String, v[1] as String)) } }
            "to_date" -> { arity(2); BCall(Date, listOf(text(0), text(1)), true, name) { v, _ -> val ld = DateFormat.toLocal(DateFormat.parse(v[0] as String, v[1] as String)).toLocalDate(); PgDate((ld.toEpochDay() - Temporal.EPOCH_DAYS).toInt()) } }
            "to_timestamp" -> {
                if (args.size == 1) BCall(Timestamptz, listOf(a.coerce(args[0], Float8)), true, name) { v, _ -> val s = v[0] as Double; if (s.isNaN() || s.isInfinite()) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp cannot be NaN or infinity"); PgTimestamp(Math.round((s - 946_684_800.0) * 1_000_000.0)) }
                else { arity(2); BCall(Timestamptz, listOf(text(0), text(1)), true, name) { v, c ->
                    val f = DateFormat.parse(v[0] as String, v[1] as String); val local = DateFormat.toLocal(f)
                    val localMicros = (local.toLocalDate().toEpochDay() - Temporal.EPOCH_DAYS) * Temporal.USECS_PER_DAY + local.toLocalTime().toNanoOfDay() / 1000
                    PgTimestamp(if (f.offsetSeconds != null) localMicros - f.offsetSeconds!! * Temporal.USECS_PER_SEC else Timestamptz.toUtc(localMicros, c.env.session.timeZone, v[0] as String)) } }
            }
            // ---- regular expressions ----
            "regexp_replace" -> { arity(3, 4); BCall(Text, args.indices.map { text(it) }, true, name) { v, _ ->
                val flags = v.getOrNull(3) as String? ?: ""; val m = Regex.pattern(v[1] as String, 'i' in flags).matcher(v[0] as String); val repl = replacement(v[2] as String)
                val sb = StringBuilder(); var last = 0; var found = false
                while (m.find()) { found = true; sb.append((v[0] as String), last, m.start()); repl(m, sb); last = m.end(); if ('g' !in flags) break; if (m.end() == m.start()) { if (m.end() >= (v[0] as String).length) break; sb.append((v[0] as String)[m.end()]); last = m.end() + 1; m.region(last, (v[0] as String).length) } }
                if (!found) v[0] else { sb.append((v[0] as String).substring(minOf(last, (v[0] as String).length))); sb.toString() } } }
            "regexp_match" -> { arity(2, 3); BCall(ArrayType(Text), args.indices.map { text(it) }, true, name) { v, _ ->
                val m = Regex.pattern(v[1] as String, 'i' in (v.getOrNull(2) as String? ?: "")).matcher(v[0] as String)
                if (!m.find()) null else if (m.groupCount() == 0) listOf(m.group()) else (1..m.groupCount()).map { m.group(it) } } }
            "regexp_like" -> { arity(2, 3); BCall(Bool, args.indices.map { text(it) }, true, name) { v, _ -> Regex.pattern(v[1] as String, 'i' in (v.getOrNull(2) as String? ?: "")).matcher(v[0] as String).find() } }
            "regexp_count" -> { arity(2, 3, 4); BCall(Int4, listOf(text(0), text(1)) + args.drop(2).mapIndexed { i, _ -> if (i == 0) int(2) else text(3) }, true, name) { v, _ ->
                val s = v[0] as String; val start = (v.getOrNull(2) as Int?) ?: 1; val m = Regex.pattern(v[1] as String, 'i' in (v.getOrNull(3) as String? ?: "")).matcher(s)
                m.region(minOf(maxOf(start - 1, 0), s.length), s.length); var n = 0; while (m.find()) { n++; if (m.end() == m.start() && m.end() >= s.length) break }; n } }
            "regexp_split_to_array" -> { arity(2, 3); BCall(ArrayType(Text), args.indices.map { text(it) }, true, name) { v, _ -> regexpSplit(v[0] as String, v[1] as String, (v.getOrNull(2) as String?) ?: "") } }
            "regexp_instr", "regexp_substr" -> {
                val instr = name == "regexp_instr"
                if (args.size !in 2..(if (instr) 7 else 6)) noFn(name, args)
                val kinds = if (instr) listOf('t', 't', 'i', 'i', 'i', 't', 'i') else listOf('t', 't', 'i', 'i', 't', 'i')
                BCall(if (instr) Int4 else Text, args.indices.map { if (kinds[it] == 't') text(it) else int(it) }, true, name) { v, _ ->
                    val s = v[0] as String; val start = (v.getOrNull(2) as Int?) ?: 1; val nth = (v.getOrNull(3) as Int?) ?: 1
                    val endOpt = if (instr) (v.getOrNull(4) as Int?) ?: 0 else 0
                    val flags = (if (instr) v.getOrNull(5) else v.getOrNull(4)) as String? ?: ""
                    val sub = ((if (instr) v.getOrNull(6) else v.getOrNull(5)) as Int?) ?: 0
                    if (start < 1) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid value for parameter \"start\": $start")
                    if (nth < 1) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid value for parameter \"n\": $nth")
                    if (sub < 0) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid value for parameter \"subexpr\": $sub")
                    val m = Regex.pattern(v[1] as String, 'i' in flags).matcher(s)
                    m.region(minOf(start - 1, s.length), s.length)
                    var k = 0; var found = false
                    while (m.find()) { k++; if (k == nth) { found = true; break }; if (m.end() == m.start() && m.end() >= s.length) break }
                    if (!found || sub > m.groupCount() || (sub > 0 && m.group(sub) == null)) { if (instr) 0 else null }
                    else if (instr) (if (endOpt == 1) m.end(sub) + 1 else m.start(sub) + 1) else m.group(sub)
                } }
            "similar_to" -> { arity(2, 3); BCall(Bool, args.indices.map { text(it) }, true, name) { v, _ -> Regex.pattern("(?s)" + similarToRegex(v[1] as String, (v.getOrNull(2) as String?) ?: "\\"), false).matcher(v[0] as String).matches() } }
            "similar_to_escape" -> { arity(1, 2); BCall(Text, args.indices.map { text(it) }, true, name) { v, _ -> similarToRegex(v[0] as String, (v.getOrNull(1) as String?) ?: "\\") } }
            else -> null
        }
    }

    private fun formatTemporal(v: Any, t: PgType, fmt: String, session: Session): String? {
        if (fmt.isEmpty()) return null
        fun ldt(localMicros: Long) = LocalDateTime.of(LocalDate.ofEpochDay(Math.floorDiv(localMicros, Temporal.USECS_PER_DAY) + Temporal.EPOCH_DAYS), LocalTime.ofNanoOfDay(Math.floorMod(localMicros, Temporal.USECS_PER_DAY) * 1000))
        return when (t) {
            Date -> { val d = v as PgDate; if (d == PgDate.INFINITY || d == PgDate.NEG_INFINITY) null else DateFormat.format(LocalDate.ofEpochDay(d.days + Temporal.EPOCH_DAYS).atStartOfDay(), fmt, null, null) }
            Timestamp -> { val ts = v as PgTimestamp; if (ts == PgTimestamp.INFINITY || ts == PgTimestamp.NEG_INFINITY) null else DateFormat.format(ldt(ts.micros), fmt, null, null) }
            else -> { val ts = v as PgTimestamp; if (ts == PgTimestamp.INFINITY || ts == PgTimestamp.NEG_INFINITY) null else {
                val zone = session.timeZone; val off = zone.rules.getOffset(java.time.Instant.ofEpochSecond(Math.floorDiv(ts.micros, Temporal.USECS_PER_SEC) + 946_684_800L)).totalSeconds
                DateFormat.format(ldt(Timestamptz.toLocal(ts.micros, zone)), fmt, zone, off) } }
        }
    }

    fun quoteIdent(s: String): String =
        if (s.isNotEmpty() && (s[0].isLowerCase() || s[0] == '_') && s.all { it.isLowerCase() && it.code < 128 || it.isDigit() && it.code < 128 || it == '_' || it == '$' } && s !in RESERVED) s else "\"" + s.replace("\"", "\"\"") + "\""

    private val RESERVED = setOf("select", "from", "where", "table", "user", "order", "group", "by", "and", "or", "not", "null", "true", "false", "primary", "foreign", "references", "check", "default", "unique", "column", "create", "all", "as", "case", "end", "limit", "offset", "union", "on", "in", "is", "like", "join", "left", "right", "inner", "outer", "when", "then", "else", "having", "distinct", "desc", "asc", "grant", "analyse", "analyze", "any", "array", "both", "cast", "constraint", "current_date", "current_time", "current_timestamp", "current_user", "do", "except", "fetch", "for", "intersect", "into", "leading", "localtime", "localtimestamp", "only", "placing", "returning", "session_user", "some", "symmetric", "to", "trailing", "using", "variadic", "window", "with")

    fun quoteLiteral(s: String): String = (if (s.contains('\\')) "E" else "") + "'" + s.replace("'", "''").replace("\\", "\\\\") + "'"

    /** The replacement text of `regexp_replace`: `\1`..`\9` are groups, `\&` the whole match, `\\` a backslash. */
    private fun replacement(r: String): (java.util.regex.Matcher, StringBuilder) -> Unit = { m, sb ->
        var i = 0
        while (i < r.length) {
            val ch = r[i]
            if (ch == '\\' && i + 1 < r.length) {
                val n = r[i + 1]
                when { n in '1'..'9' -> { val g = n - '0'; if (g <= m.groupCount()) m.group(g)?.let { sb.append(it) } }; n == '&' -> sb.append(m.group()); n == '\\' -> sb.append('\\'); else -> sb.append(n) }
                i += 2
            } else { sb.append(ch); i++ }
        }
    }

    /** SQL `SIMILAR TO` pattern to a Java regex that must match the whole string: `%` and `_` are wildcards, the escape character quotes the next one, `.` `^` `$` are literal. */
    fun similarToRegex(p: String, escape: String): String {
        val sb = StringBuilder("^(?:")
        val esc = escape.firstOrNull()
        var i = 0; var inClass = false
        while (i < p.length) {
            val c = p[i]
            when {
                esc != null && c == esc && i + 1 < p.length -> { val n = p[i + 1]; if (n.isLetterOrDigit()) sb.append(n) else sb.append('\\').append(n); i++ }
                inClass -> { sb.append(c); if (c == ']') inClass = false }
                c == '[' -> { sb.append(c); inClass = true }
                c == '%' -> sb.append(".*")
                c == '_' -> sb.append('.')
                c == '.' || c == '^' || c == '$' -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
            i++
        }
        return sb.append(")$").toString()
    }

    /** `format(fmt, args...)`: `%s` (value as text), `%I` (identifier), `%L` (literal), `%%`, optional position (`%2$s`), `-` and width. */
    private fun format(fmt: String, vals: List<Any?>, types: List<PgType>, session: Session): String {
        val sb = StringBuilder(); var i = 0; var next = 0
        fun textOf(idx: Int): String? = vals.getOrNull(idx)?.let { v -> types[idx].format(v, session) }
        while (i < fmt.length) {
            val c = fmt[i]
            if (c != '%') { sb.append(c); i++; continue }
            i++
            if (i >= fmt.length) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unterminated format() type specifier").also { it.hint = "For a single \"%\" use \"%%\"." }
            if (fmt[i] == '%') { sb.append('%'); i++; continue }
            var pos = -1; val start = i
            while (i < fmt.length && fmt[i].isDigit()) i++
            if (i < fmt.length && fmt[i] == '$' && i > start) { pos = fmt.substring(start, i).toInt(); i++ } else i = start
            var left = false; if (i < fmt.length && fmt[i] == '-') { left = true; i++ }
            val ws = i; while (i < fmt.length && fmt[i].isDigit()) i++
            val width = if (i > ws) fmt.substring(ws, i).toInt() else 0
            if (i >= fmt.length) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unterminated format() type specifier").also { it.hint = "For a single \"%\" use \"%%\"." }
            val conv = fmt[i++]
            val idx = if (pos > 0) pos - 1 else next++
            if (idx >= vals.size) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "too few arguments for format()")
            val s = textOf(idx)
            val out = when (conv) {
                's' -> s ?: ""
                'I' -> if (s == null) throw PgException("22004", "null values cannot be formatted as an SQL identifier") else quoteIdent(s)
                'L' -> s?.let(::quoteLiteral) ?: "NULL"
                else -> throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized format() type specifier \"$conv\"").also { it.hint = "For a single \"%\" use \"%%\"." }
            }
            val pad = maxOf(0, width - out.codePointCount(0, out.length))
            sb.append(if (left) out + " ".repeat(pad) else " ".repeat(pad) + out)
        }
        return sb.toString()
    }
}
