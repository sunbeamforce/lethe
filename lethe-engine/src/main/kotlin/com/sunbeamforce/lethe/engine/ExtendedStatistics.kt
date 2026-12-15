// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * An extended statistics object (`CREATE STATISTICS`). It is kept and shown by the catalogs and `pg_get_statisticsobjdef`; Lethe's planner does not read it and
 * `ANALYZE` does not fill `pg_statistic_ext_data`, so the statistics change no result.
 */
internal class StatsObject(var schema: String, var name: String, var owner: String, val table: Table, val kinds: String, val columns: MutableList<String>, val exprs: List<Expr>, var target: Int?)

/** `CREATE STATISTICS`, `ALTER STATISTICS` and `DROP STATISTICS`, and the text `pg_get_statisticsobjdef` writes. */
internal class ExtendedStatistics(private val s: EngineSession) {
    private val db get() = s.db

    fun create(st: S.CreateStatistics): Result {
        val table = relation(st.table)
        val items = st.items
        val columnNames = items.mapNotNull { it.column }
        for (c in columnNames) if (table.columnIndex(c) < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$c\" does not exist")
        if (columnNames.size != columnNames.toSet().size) throw PgException(SqlState.DUPLICATE_COLUMN, "duplicate column name in statistics definition")
        val exprs = items.mapNotNull { it.expr }
        if (exprs.map { Deparse.expr(it) }.let { it.size != it.toSet().size }) throw PgException(SqlState.DUPLICATE_COLUMN, "duplicate expression in statistics definition")
        if (items.size < 2 && exprs.isEmpty()) throw PgException("42P17", "extended statistics require at least 2 columns")
        val kinds = st.kinds.map { k -> when (k) { "ndistinct" -> 'd'; "dependencies" -> 'f'; "mcv" -> 'm'; else -> throw PgException(SqlState.SYNTAX_ERROR, "unrecognized statistics kind \"$k\"") } }.toSet()
        val kindText = (if (kinds.isEmpty()) "dfm" else "dfm".filter { it in kinds }) + (if (exprs.isNotEmpty()) "e" else "")
        val schema = s.createSchemaOf(st.name ?: QName(null, "x"))
        val name = st.name?.name ?: autoName(schema, table, items)
        if (find(schema, name) != null) {
            if (st.ifNotExists) return Result.Command("CREATE STATISTICS")
            throw PgException("42710", "statistics object \"$name\" already exists")
        }
        val obj = StatsObject(schema, name, s.currentUserName(), table, kindText, columnNames.toMutableList(), exprs, null)
        db.addStatistics(obj); s.undo += { db.removeStatistics(obj) }
        return Result.Command("CREATE STATISTICS")
    }

    /** `<table>_<column>_..._stat`, with a number added until the name is free, as the server chooses it. */
    private fun autoName(schema: String, table: Table, items: List<S.StatsItem>): String {
        val parts = listOf(table.name) + items.map { it.column ?: "expr" } + "stat"
        val base = parts.joinToString("_").take(63)
        var name = base; var n = 0
        while (find(schema, name) != null) { n++; name = base.take(63 - n.toString().length) + n }
        return name
    }

    private fun relation(n: QName): Table {
        val schema = s.schemaOf(n)
        db.table(schema, n.name)?.let { return it }
        if (db.view(schema, n.name) != null) throw PgException("42809", "cannot define statistics for relation \"${n.name}\"").withDetail("This operation is not supported for views.")
        if (db.sequence(schema, n.name) != null) throw PgException("42809", "cannot define statistics for relation \"${n.name}\"").withDetail("This operation is not supported for sequences.")
        throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${n.name}\" does not exist")
    }

    /** The statistics object a name stands for: the schema when given, else the first schema of the search path that has it. */
    private fun find(schema: String, name: String): StatsObject? = db.allStatistics().firstOrNull { it.schema == schema && it.name == name }
    fun lookup(n: QName): StatsObject? =
        if (n.schema != null) find(s.schemaFor(n.schema!!), n.name) else s.relationPath().firstNotNullOfOrNull { find(it, n.name) }

    fun alter(st: S.AlterStatistics): Result {
        val o = lookup(st.name) ?: run {
            if (st.ifExists) return Result.Command("ALTER STATISTICS")
            throw PgException(SqlState.UNDEFINED_OBJECT, "statistics object \"${st.name.name}\" does not exist")
        }
        when (st.action) {
            "RENAME" -> {
                val new = st.argument!!
                if (find(o.schema, new) != null) throw PgException("42710", "statistics object \"$new\" already exists in schema \"${o.schema}\"")
                val old = o.name; o.name = new; s.undo += { o.name = old }
            }
            "OWNER" -> {
                val new = st.argument!!
                if (!(new == s.userName || new == "postgres" || db.roles.contains(new))) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$new\" does not exist")
                val old = o.owner; o.owner = new; s.undo += { o.owner = old }
            }
            "SCHEMA" -> {
                val new = s.schemaFor(st.argument!!)
                if (find(new, o.name) != null) throw PgException("42710", "statistics object \"${o.name}\" already exists in schema \"$new\"")
                val old = o.schema; o.schema = new; s.undo += { o.schema = old }
            }
            else -> {
                val t = st.target!!
                if (t < -1) throw PgException("22023", "statistics target $t is too low")
                if (t > 10000) throw PgException("22023", "statistics target $t is too high")
                val old = o.target; o.target = t; s.undo += { o.target = old }
            }
        }
        return Result.Command("ALTER STATISTICS")
    }

    fun drop(st: S.DropStatistics): Result {
        for (n in st.names) {
            val o = lookup(n)
            if (o == null) { if (st.ifExists) continue; throw PgException(SqlState.UNDEFINED_OBJECT, "statistics object \"${n.name}\" does not exist") }
            db.removeStatistics(o); s.undo += { db.addStatistics(o) }
        }
        return Result.Command("DROP STATISTICS")
    }

    /** The statistics of [table] that name [column] (or all of the table's when it is null) go with it. */
    fun dropFor(table: Table, column: String? = null) {
        for (o in db.allStatistics().filter { it.table === table && (column == null || column in it.columns || it.exprs.any { e -> column in Deparse.expr(e).split(Regex("\\W+")) }) }) {
            db.removeStatistics(o); s.undo += { db.addStatistics(o) }
        }
    }

    fun renameColumn(table: Table, from: String, to: String) {
        for (o in db.allStatistics().filter { it.table === table && from in it.columns }) {
            val before = o.columns.toList(); o.columns.replaceAll { if (it == from) to else it }; s.undo += { o.columns.clear(); o.columns.addAll(before) }
        }
    }

    companion object {
        /** The items in the order the server writes them: the columns, then the expressions. */
        fun items(o: StatsObject): List<String> = o.columns.map { Library.quoteIdent(it) } + o.exprs.map { e -> Deparse.expr(e).let { t -> if (wrapped(t)) t else "($t)" } }
        /** Whether one pair of parentheses encloses all of [t]. */
        private fun wrapped(t: String): Boolean {
            if (!t.startsWith("(") || !t.endsWith(")")) return false
            var depth = 0
            for ((i, c) in t.withIndex()) { if (c == '(') depth++ else if (c == ')') { depth--; if (depth == 0 && i < t.length - 1) return false } }
            return true
        }

        /** `pg_get_statisticsobjdef`: the statement that makes the object. */
        fun definition(s: EngineSession, o: StatsObject): String {
            val kinds = StringBuilder()
            val enabled = listOf('d' to "ndistinct", 'f' to "dependencies", 'm' to "mcv").filter { it.first in o.kinds }
            if (enabled.size != 3) kinds.append(" (").append(enabled.joinToString(", ") { it.second }).append(")")
            val tableName = s.relationDisplay(s.db.oidOf(o.table))
            return "CREATE STATISTICS " + Library.quoteIdent(o.schema) + "." + Library.quoteIdent(o.name) + kinds + " ON " + items(o).joinToString(", ") + " FROM " + tableName
        }
    }
}
