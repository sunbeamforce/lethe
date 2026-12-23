// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.SelectItem
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * `COPY` in text and CSV format against STDIN and STDOUT (the server's file system and programs are refused: an in-memory test database has nothing to read there).
 * COPY TO builds its output at once; COPY FROM answers with a [Result.CopyIn] that the server completes with the data the client sent.
 */
internal class CopyCommands(private val s: EngineSession) {
    private class Format(val csv: Boolean, val delimiter: Char, val nullString: String, val quote: Char, val escape: Char, val header: String?)

    private fun format(o: S.CopyOptions): Format {
        if (o.binary) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY binary format is not supported yet")
        val enc = o.encoding
        if (enc != null && enc.lowercase().replace("-", "") != "utf8") throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY encoding \"$enc\" is not supported: the database encoding is UTF8")
        fun single(v: String?, what: String): Char? {
            if (v == null) return null
            if (v.length != 1 || v[0].code > 127) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY $what must be a single one-byte character")
            return v[0]
        }
        val delim = single(o.delimiter, "delimiter") ?: if (o.csv) ',' else '\t'
        if (delim == '\n' || delim == '\r') throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY delimiter cannot be newline or carriage return")
        val quote = single(o.quote, "quote") ?: '"'
        val escape = single(o.escape, "escape") ?: quote
        if (!o.csv) {
            if (o.quote != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY quote available only in CSV mode")
            if (o.escape != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY escape available only in CSV mode")
            if (o.forceQuote != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY force quote available only in CSV mode")
            if (o.forceNotNull.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY force not null available only in CSV mode")
            if (o.forceNull.isNotEmpty()) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY force null available only in CSV mode")
        } else {
            if (delim == quote) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY delimiter and quote must be different")
        }
        val nul = o.nullString ?: if (o.csv) "" else "\\N"
        if (nul.contains('\n') || nul.contains('\r')) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY null representation cannot use newline or carriage return")
        if (o.csv && nul.contains(delim)) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "delimiter character must not appear in the NULL specification")
        return Format(o.csv, delim, nul, quote, escape, o.header?.let { if (it == "match") "match" else if (it == "true" || it == "on" || it == "1") "true" else null })
    }

    fun run(st: S.Copy): Result {
        s.enforce.requireCopyTarget(st.target, st.from)
        if (st.target == "FILE" || st.target == "PROGRAM")
            throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY ${if (st.from) "FROM" else "TO"} a server ${if (st.target == "FILE") "file" else "program"} is not supported").also { it.hint = "Use COPY ... ${if (st.from) "FROM STDIN" else "TO STDOUT"}; there is no server file system in an in-memory test database." }
        val f = format(st.options)
        st.table?.let { name ->
            val table = s.relationOf(name) as? Table
            if (table?.foreignServer != null) {
                if (!st.from) {
                    throw PgException("42809", "cannot copy from foreign table \"${table.name}\"")
                        .also { it.hint = "Try the COPY (SELECT ...) TO variant." }
                }
                throw PgException("42809", "cannot copy to foreign table \"${table.name}\"")
            }
        }
        return if (st.from) copyFrom(st, f) else copyTo(st, f)
    }

    // ---- COPY TO STDOUT ------------------------------------------------------------------------------------------------------------

    private fun copyTo(st: S.Copy, f: Format): Result {
        val q = st.query
        if (q != null && q !is S.Select) return copyOutOfDml(q, st, f)
        val select: S.Select = (q as S.Select?) ?: run {
            val name = st.table!!
            val rel = s.relationOf(name)
            if (rel is View) throw PgException("42809", "cannot copy from view \"${rel.name}\"").also { it.hint = "Try the COPY (SELECT ...) TO variant." }
            if (rel !is Table) throw PgException("42809", "cannot copy from \"${rel.name}\"")
            if (rel.matviewQuery != null) throw PgException("42809", "cannot copy from materialized view \"${rel.name}\"").also { it.hint = "Try the COPY (SELECT ...) TO variant." }
            val cols = st.columns.ifEmpty { rel.columns.map { it.name } }
            for (c in cols) if (rel.columnIndex(c) < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$c\" of relation \"${rel.name}\" does not exist")
            S.Select(cols.map { SelectItem.Item(Expr.ColumnRef(null, it), null) }, listOf(com.sunbeamforce.lethe.sql.TableRef(name, null)), null, emptyList(), null, null)
        }
        val plan = s.queries.planSelect(select, Analyzer(s.session), null)
        val rows = plan.run(EvalContext(emptyArray(), s), s.snapshot())
        return copyOut(plan.columns, rows, st, f)
    }

    /** `COPY (INSERT|UPDATE|DELETE|MERGE ... RETURNING ...) TO STDOUT`: the statement runs and its RETURNING rows are what is copied. */
    private fun copyOutOfDml(q: S, st: S.Copy, f: Format): Result {
        val a = Analyzer(s.session)
        val p = when (q) {
            is S.Insert -> s.dml.planInsert(q, a)
            is S.Update -> s.dml.planUpdate(q, a)
            is S.Delete -> s.dml.planDelete(q, a)
            is S.Merge -> s.dml.planMerge(q, a)
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY query must be a SELECT, INSERT, UPDATE, DELETE or MERGE")
        }
        val cols = p.columns ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY query must have a RETURNING clause")
        val r = p.run(EvalContext(emptyArray(), s)) as? Result.Rows ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY query must have a RETURNING clause")
        return copyOut(cols, r.rows, st, f)
    }

    private fun copyOut(columns: List<ColumnInfo>, rows: List<Array<Any?>>, st: S.Copy, f: Format): Result {
        val out = ArrayList<ByteArray>()
        if (f.header != null) out += line(columns.map { it.name }, f, columns.indices.map { false }, header = true).toByteArray()
        val forceQuote = st.options.forceQuote
        for (r in rows) {
            val texts = r.mapIndexed { i, v -> v?.let { columns[i].type.format(it, s.session) } }
            val force = columns.mapIndexed { i, c -> forceQuote != null && (forceQuote.isEmpty() || c.name in forceQuote) }
            out += line(texts, f, force).toByteArray()
        }
        return Result.CopyOut(columns, out, rows.size.toLong())
    }

    private fun line(values: List<String?>, f: Format, forceQuote: List<Boolean>, header: Boolean = false): String {
        val sb = StringBuilder()
        values.forEachIndexed { i, v ->
            if (i > 0) sb.append(f.delimiter)
            if (v == null) { sb.append(if (f.csv) f.nullString else f.nullString); return@forEachIndexed }
            if (f.csv) {
                val needs = forceQuote.getOrElse(i) { false } || v.isEmpty() && f.nullString.isEmpty() || v == f.nullString || v.any { it == f.delimiter || it == f.quote || it == '\n' || it == '\r' } || (v == "\\." )
                if (!needs) sb.append(v) else {
                    sb.append(f.quote)
                    for (c in v) { if (c == f.quote || c == f.escape) sb.append(f.escape); sb.append(c) }
                    sb.append(f.quote)
                }
            } else for (c in v) when (c) {
                '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t"); '\b' -> sb.append("\\b"); '\u000c' -> sb.append("\\f"); '\u000b' -> sb.append("\\v")
                else -> { if (c == f.delimiter) sb.append('\\'); sb.append(c) }
            }
        }
        return sb.append('\n').toString()
    }

    // ---- COPY FROM STDIN -----------------------------------------------------------------------------------------------------------

    private fun copyFrom(st: S.Copy, f: Format): Result {
        if (st.query != null) throw PgException(SqlState.SYNTAX_ERROR, "COPY (query) cannot be used with FROM")
        val name = st.table!!
        val rel = s.relationOf(name)
        if (rel !is Table) throw PgException("42809", "cannot copy to ${if (rel is View) "view" else "relation"} \"${rel.name}\"")
        if (rel.matviewQuery != null) throw PgException("42809", "cannot copy to materialized view \"${rel.name}\"")
        val cols = st.columns.ifEmpty { rel.columns.filter { it.generated == null }.map { it.name } }
        s.enforce.requireWrite(rel, 'a', cols)
        for (c in cols) if (rel.columnIndex(c) < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$c\" of relation \"${rel.name}\" does not exist")
        val o = st.options
        for (c in o.forceNotNull + o.forceNull) if (c !in cols) throw PgException(SqlState.INVALID_COLUMN_REFERENCE, "FORCE_NOT_NULL column \"$c\" not referenced by COPY")
        return Result.CopyIn(cols.size) { data -> insert(name, rel, cols, f, o, String(data, Charsets.UTF_8)) }
    }

    private class Reader(val text: String) { var pos = 0; val done get() = pos >= text.length }

    /** The records of [text] as lists of fields (null for SQL NULL). */
    private fun records(text: String, f: Format, o: S.CopyOptions, columns: List<String>): List<List<String?>> {
        val out = ArrayList<List<String?>>()
        var i = 0; val n = text.length
        if (!f.csv) {
            while (i < n) {
                var end = text.indexOf('\n', i); if (end < 0) end = n
                var lineEnd = end; if (lineEnd > i && text[lineEnd - 1] == '\r') lineEnd--
                val line = text.substring(i, lineEnd); i = end + 1
                if (line == "\\.") break
                val fields = ArrayList<String?>(); val cur = StringBuilder(); var raw = StringBuilder(); var j = 0
                fun finish() { val r = raw.toString(); fields += if (r == f.nullString) null else cur.toString(); cur.setLength(0); raw = StringBuilder() }
                while (j < line.length) {
                    val c = line[j]
                    if (c == f.delimiter) { finish(); j++; continue }
                    if (c == '\\' && j + 1 < line.length) {
                        raw.append(c); val d = line[j + 1]; raw.append(d); j += 2
                        when (d) {
                            'b' -> cur.append('\b'); 'f' -> cur.append('\u000c'); 'n' -> cur.append('\n'); 'r' -> cur.append('\r'); 't' -> cur.append('\t'); 'v' -> cur.append('\u000b')
                            in '0'..'7' -> { var v = d - '0'; var k = 0; while (k < 2 && j < line.length && line[j] in '0'..'7') { v = v * 8 + (line[j] - '0'); raw.append(line[j]); j++; k++ }; cur.append(v.toChar()) }
                            'x' -> { var v = 0; var k = 0; while (k < 2 && j < line.length && Character.digit(line[j], 16) >= 0) { v = v * 16 + Character.digit(line[j], 16); raw.append(line[j]); j++; k++ }; if (k == 0) cur.append('x') else cur.append(v.toChar()) }
                            else -> cur.append(d)
                        }
                        continue
                    }
                    raw.append(c); cur.append(c); j++
                }
                finish()
                out += fields
            }
        } else {
            while (i < n) {
                val fields = ArrayList<String?>()
                var recordDone = false
                while (!recordDone) {
                    val cur = StringBuilder(); var quoted = false
                    if (i < n && text[i] == f.quote) {
                        quoted = true; i++
                        while (true) {
                            if (i >= n) throw PgException("22P04", "unterminated CSV quoted field")
                            val c = text[i]
                            if (c == f.escape && f.escape != f.quote && i + 1 < n && (text[i + 1] == f.quote || text[i + 1] == f.escape)) { cur.append(text[i + 1]); i += 2; continue }
                            if (c == f.quote) { if (i + 1 < n && text[i + 1] == f.quote && f.escape == f.quote) { cur.append(f.quote); i += 2; continue }; i++; break }
                            cur.append(c); i++
                        }
                    }
                    while (i < n && text[i] != f.delimiter && text[i] != '\n' && text[i] != '\r') { if (quoted) { cur.append(text[i]) } else cur.append(text[i]); i++ }
                    val value = cur.toString()
                    val isNull = !quoted && value == f.nullString
                    fields += if (isNull) { if (columns.getOrNull(fields.size) in o.forceNotNull) value else null } else if (quoted && columns.getOrNull(fields.size) in o.forceNull && value == f.nullString) null else value
                    if (i < n && text[i] == f.delimiter) { i++; continue }
                    if (i < n && text[i] == '\r') i++
                    if (i < n && text[i] == '\n') i++
                    recordDone = true
                }
                if (fields.size == 1 && fields[0] == "\\.") break
                out += fields
            }
        }
        return out
    }

    private fun insert(name: com.sunbeamforce.lethe.sql.QName, rel: Table, columns: List<String>, f: Format, o: S.CopyOptions, text: String): Long {
        var recs = records(text, f, o, columns)
        if (f.header != null && recs.isNotEmpty()) {
            val h = recs.first(); recs = recs.drop(1)
            if (f.header == "match") {
                if (h.size != columns.size) throw PgException("22P04", "wrong number of fields in header line: got ${h.size}, expected ${columns.size}")
                h.forEachIndexed { i, v -> if (v != columns[i]) throw PgException("22P04", "column name mismatch in header line field ${i + 1}: got \"${v ?: "null"}\", expected \"${columns[i]}\"") }
            }
        }
        for (r in recs) {
            if (r.size < columns.size) throw PgException("22P04", "missing data for column \"${columns[r.size]}\"")
            if (r.size > columns.size) throw PgException("22P04", "extra data after last expected column")
        }
        val ctx = EvalContext(emptyArray(), s)
        var n = 0L
        for (batch in recs.chunked(500)) {
            val rows = batch.map { r -> r.map { v -> if (v == null) Expr.Const(Expr.Const.Kind.NULL, null) else Expr.Const(Expr.Const.Kind.STRING, v) } }
            s.dml.planInsert(S.Insert(name, columns, rows, null, emptyList()), Analyzer(s.session)).run(ctx)
            n += batch.size
        }
        return n
    }
}
