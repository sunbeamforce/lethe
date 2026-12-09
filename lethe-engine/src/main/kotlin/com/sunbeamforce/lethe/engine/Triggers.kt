// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException

/**
 * Firing triggers around INSERT, UPDATE and DELETE: BEFORE row triggers (which may change or skip the row), AFTER row triggers (queued until the statement has processed all
 * its rows) and statement-level triggers. Within one event, triggers run in name order.
 */
internal class Triggers(private val s: EngineSession, private val pl: () -> PlInterpreter) {
    private class Event(val def: TriggerDef, val op: String, val old: Array<Any?>?, val new: Array<Any?>?)
    private val queues = ArrayDeque<ArrayList<Event>>()
    private var depth = 0

    private fun matching(t: Table, op: String, timing: String, row: Boolean, changed: Set<Int>?): List<TriggerDef> =
        if (t.triggers.isEmpty()) emptyList()
        else t.triggers.filter { it.enabled && it.timing == timing && it.forEachRow == row && op in it.events && (op != "UPDATE" || it.updateColumns == null || changed == null || it.updateColumns.any { c -> c in changed }) }.sortedBy { it.name }

    private fun whenHolds(d: TriggerDef, old: Array<Any?>?, new: Array<Any?>?): Boolean {
        val w = d.whenBound ?: return true
        val n = d.table.columns.size
        val row = arrayOfNulls<Any?>(2 * n)
        old?.let { System.arraycopy(it, 0, row, 0, n) }; new?.let { System.arraycopy(it, 0, row, n, n) }
        return w.eval(row, EvalContext(emptyArray(), s)) == true
    }

    private fun run(d: TriggerDef, op: String, old: Array<Any?>?, new: Array<Any?>?): PlRecord? {
        if (++depth > 64) { depth = 0; throw PgException("54001", "stack depth limit exceeded").also { it.hint = "Triggers that fire each other without end hit this limit." } }
        try { return pl().callTrigger(d, op, old, new) } finally { if (depth > 0) depth-- }
    }

    /** Runs [body] (a whole DML statement against [t]) with its statement triggers and the AFTER row triggers its rows queue. */
    fun <T> withStatement(t: Table, op: String, changed: Set<Int>? = null, body: () -> T): T {
        if (t.triggers.isEmpty()) return body()
        return statement(t, op, changed, body)
    }

    private fun <T> statement(t: Table, op: String, changed: Set<Int>?, body: () -> T): T {
        for (d in matching(t, op, "BEFORE", false, changed)) run(d, op, null, null)
        queues.addLast(ArrayList())
        val result: T
        try { result = body() } catch (e: Throwable) { queues.removeLast(); throw e }
        val events = queues.removeLast()
        for (e in events) {
            if (e.def.constraint && s.isDeferred(e.def.name, e.def.deferrable, e.def.initiallyDeferred)) s.queueDeferred(EngineSession.DeferredCheck(e.def.name) { run(e.def, e.op, e.old, e.new) })
            else run(e.def, e.op, e.old, e.new)
        }
        for (d in matching(t, op, "AFTER", false, changed)) run(d, op, null, null)
        return result
    }

    /** INSTEAD OF row triggers of a view: the row the operation ends up with (the new row, or the old one for DELETE), or null when a trigger returned NULL (the row is skipped). */
    fun insteadRow(v: View, op: String, old: Array<Any?>?, new: Array<Any?>?): Array<Any?>? {
        var cur = new
        for (d in v.triggers.filter { it.enabled && it.timing == "INSTEAD" && op in it.events && (op != "UPDATE" || it.updateColumns == null) }.sortedBy { it.name }) {
            if (!whenHolds(d, old, cur)) continue
            val r = run(d, op, old, cur) ?: return null
            if (op != "DELETE") cur = r.values
        }
        return if (op == "DELETE") old else cur
    }

    /** BEFORE INSERT row triggers: the row to insert (possibly changed), or null to skip it. */
    fun beforeInsert(t: Table, vals: Array<Any?>): Array<Any?>? {
        var cur = vals
        for (d in matching(t, "INSERT", "BEFORE", true, null)) {
            if (!whenHolds(d, null, cur)) continue
            cur = run(d, "INSERT", null, cur)?.values ?: return null
        }
        return cur
    }

    fun beforeUpdate(t: Table, old: Array<Any?>, vals: Array<Any?>, changed: Set<Int>): Array<Any?>? {
        var cur = vals
        for (d in matching(t, "UPDATE", "BEFORE", true, changed)) {
            if (!whenHolds(d, old, cur)) continue
            cur = run(d, "UPDATE", old, cur)?.values ?: return null
        }
        return cur
    }

    fun beforeDelete(t: Table, old: Array<Any?>): Boolean {
        for (d in matching(t, "DELETE", "BEFORE", true, null)) {
            if (!whenHolds(d, old, null)) continue
            if (run(d, "DELETE", old, null) == null) return false
        }
        return true
    }

    private fun queue(t: Table, op: String, old: Array<Any?>?, new: Array<Any?>?, changed: Set<Int>?) {
        val q = queues.lastOrNull() ?: return
        for (d in matching(t, op, "AFTER", true, changed)) if (whenHolds(d, old, new)) q += Event(d, op, old?.copyOf(), new?.copyOf())
    }

    fun afterInsert(t: Table, new: Array<Any?>) { if (t.triggers.isNotEmpty()) queue(t, "INSERT", null, new, null) }
    fun afterUpdate(t: Table, old: Array<Any?>, new: Array<Any?>, changed: Set<Int>) { if (t.triggers.isNotEmpty()) queue(t, "UPDATE", old, new, changed) }
    fun afterDelete(t: Table, old: Array<Any?>) { if (t.triggers.isNotEmpty()) queue(t, "DELETE", old, null, null) }
}
