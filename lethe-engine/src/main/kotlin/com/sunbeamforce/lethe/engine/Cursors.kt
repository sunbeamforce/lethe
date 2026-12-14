// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Statement as S

/** An open cursor (SQL `DECLARE` or a PL/pgSQL `refcursor`): the rows its query produced when it was opened, and where the cursor stands. */
internal class Cursor(val name: String, val sql: String, val columns: List<ColumnInfo>, val rows: List<Array<Any?>>, val scroll: Boolean, val hold: Boolean, val declaredIn: Long) {
    /** 0 is before the first row, 1..size is on a row, size + 1 is after the last. */
    var pos = 0
}

/** The cursors of one session, keyed by name (names are case-sensitive here, as in PostgreSQL once quoting is applied). */
internal class Cursors(private val s: EngineSession) {
    val open = LinkedHashMap<String, Cursor>()
    private var unnamed = 0

    fun nextUnnamed() = "<unnamed portal ${++unnamed}>"

    fun add(c: Cursor) {
        if (open.containsKey(c.name)) throw PgException("42P03", "cursor \"${c.name}\" already exists")
        open[c.name] = c; s.undo += { open.remove(c.name) }
    }

    fun declare(st: S.DeclareCursor, sql: String): Result {
        if (!st.hold && !s.inTransactionBlock) throw PgException("25P01", "DECLARE CURSOR can only be used in transaction blocks")
        val plan = s.queries.planSelect(st.query, Analyzer(s.session), null)
        val rows = plan.run(EvalContext(emptyArray(), s), s.snapshot())
        add(Cursor(st.name, sql, plan.columns, rows, st.scroll != false, st.hold, s.topXid))
        return Result.Command("DECLARE CURSOR")
    }

    fun get(name: String): Cursor = open[name] ?: throw PgException("34000", "cursor \"$name\" does not exist")

    fun close(name: String?): Result {
        if (name == null) { val all = open.values.toList(); open.clear(); s.undo += { all.forEach { open[it.name] = it } }; return Result.Command("CLOSE CURSOR ALL") }
        val c = get(name); open.remove(name); s.undo += { open[name] = c }
        return Result.Command("CLOSE CURSOR")
    }

    /** What a FETCH or MOVE does: the rows it returns (in the order returned) and the new position, applied to [c]. */
    fun step(c: Cursor, kind: String, count: Long?): List<Array<Any?>> {
        val n = c.rows.size
        fun at(p: Int): List<Array<Any?>> = if (p in 1..n) listOf(c.rows[p - 1]) else emptyList()
        val scrollsBack = when (kind) { "BACKWARD" -> true; "RELATIVE" -> (count ?: 0) < 0; "ABSOLUTE" -> (count ?: 1).let { k -> k <= 0 || k < c.pos }; else -> false }
        if (!c.scroll && scrollsBack) throw PgException("55000", "cursor can only scan forward").also { it.hint = "Declare it with SCROLL option to enable backward scan." }
        return when (kind) {
            "FORWARD" -> {
                if (count == 0L) return at(c.pos)
                val target = c.pos.toLong() + minOf(count ?: Long.MAX_VALUE, Int.MAX_VALUE.toLong() * 2)          // FETCH/MOVE ALL is a count of Long.MAX_VALUE: it must not wrap around
                val rows = if (c.pos + 1 <= n) c.rows.subList(c.pos, minOf(n.toLong(), target).toInt()).toList() else emptyList()
                c.pos = if (target > n) n + 1 else target.toInt()
                rows
            }
            "BACKWARD" -> {
                if (count == 0L) return at(c.pos)
                val k = minOf(count ?: Long.MAX_VALUE, Int.MAX_VALUE.toLong() * 2)
                val target = c.pos.toLong() - k
                val first = maxOf(1L, target).toInt()
                val rows = ArrayList<Array<Any?>>()
                var p = minOf(c.pos - 1, n)
                while (p >= first) { rows += c.rows[p - 1]; p-- }
                c.pos = if (target < 1) 0 else target.toInt()
                rows
            }
            "ABSOLUTE" -> {
                val k = count ?: 1
                c.pos = when { k > 0 -> if (k > n) n + 1 else k.toInt(); k < 0 -> if (-k > n) 0 else n + 1 + k.toInt(); else -> 0 }
                at(c.pos)
            }
            else -> {          // RELATIVE
                val k = count ?: 0
                if (k == 0L) return at(c.pos)
                c.pos = (c.pos.toLong() + k).coerceIn(0L, (n + 1).toLong()).toInt()
                at(c.pos)
            }
        }
    }

    fun fetch(st: S.Fetch): Result {
        val c = get(st.name)
        val rows = step(c, st.kind, st.count)
        return if (st.move) Result.Command("MOVE ${rows.size}", rows.size.toLong()) else Result.Rows(c.columns, rows, "FETCH ${rows.size}")
    }

    /** At the end of a transaction: cursors that are not WITH HOLD go away (a held cursor's rows were fixed when it was declared). */
    fun transactionEnded() { open.values.removeAll { !it.hold } }
}
