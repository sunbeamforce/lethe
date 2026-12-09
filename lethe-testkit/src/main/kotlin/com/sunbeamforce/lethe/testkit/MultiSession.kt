// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.testkit

import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** One statement of a multi-session script, run on the named session. */
data class ScriptStep(val session: String, val sql: String)

/**
 * A script of statements spread over named sessions, plus `setup:` statements that run first on their own connection.
 * Text format, one statement per line (blank lines and `#` comments ignored):
 * ```
 * setup: create table t (id int primary key, v int)
 * a: begin
 * a: update t set v = v + 1 where id = 1
 * b: update t set v = v + 10 where id = 1     <- blocks until a ends; nothing says so, the runner observes it
 * a: commit
 * ```
 */
class MultiSessionScript(val name: String, val setup: List<String>, val steps: List<ScriptStep>) {
    val sessions: List<String> get() = steps.map { it.session }.distinct()

    companion object {
        fun parse(name: String, text: String): MultiSessionScript {
            val setup = ArrayList<String>(); val steps = ArrayList<ScriptStep>()
            for ((i, raw) in text.lines().withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val colon = line.indexOf(':')
                require(colon > 0 && line.substring(0, colon).matches(Regex("[a-z][a-z0-9_]*"))) { "$name line ${i + 1}: expected `session: statement`" }
                val who = line.substring(0, colon); val sql = line.substring(colon + 1).trim()
                if (who == "setup") setup += sql else steps += ScriptStep(who, sql)
            }
            return MultiSessionScript(name, setup, steps)
        }
    }
}

/**
 * Runs a [MultiSessionScript] against a server reached through [connect] and returns a trace of what happened, so the same script on real Postgres
 * and on Lethe can be compared. There are no sleeps standing in for blocking: after each step is started the runner polls `pg_stat_activity` and
 * `pg_locks` until the step has either finished or is observed waiting on a transaction that is still running. A step that finishes later (because
 * another session ended its transaction, or the server broke a deadlock) is reported as `unblocked`.
 */
class MultiSessionRunner(private val connect: () -> Connection, private val stuckAfterMs: Long = 10_000) {
    private class Pending(val index: Int, val step: ScriptStep, val pid: Int, val future: CompletableFuture<String>) { var announcedBlocked = false; var result: String? = null }

    /**
     * The trace has one line per step, in script order: `[i] session: sql -> result`, or `-> BLOCKED, then result` for a step that had to wait and finished
     * later. It records what each step did, not when; the order in which waiting steps wake up is a timing detail and is not part of the comparison.
     */
    fun run(script: MultiSessionScript): List<String> {
        val outcome = HashMap<Int, String>()
        val conns = LinkedHashMap<String, Connection>()
        val admin = connect().also { it.autoCommit = true }
        val observer = connect().also { it.autoCommit = true }
        try {
            admin.createStatement().use { st -> script.setup.forEach { st.execute(it) } }
            val pids = HashMap<String, Int>()
            for (s in script.sessions) { val c = connect().also { it.autoCommit = true }; conns[s] = c; pids[s] = pidOf(c) }
            val pending = ArrayList<Pending>()
            for ((i, step) in script.steps.withIndex()) {
                val c = conns.getValue(step.session)
                pending += Pending(i, step, pids.getValue(step.session), CompletableFuture.supplyAsync { execute(c, prepared, step.sql.replace(Regex("\\{pid:([a-z][a-z0-9_]*)}")) { pids.getValue(it.groupValues[1]).toString() }, pids) })
                settle(observer, pending, outcome)
            }
            for (p in pending) outcome[p.index] = "STILL BLOCKED AT END"
        } finally {
            conns.values.forEach { runCatching { it.close() } }; runCatching { observer.close() }; runCatching { admin.close() }
        }
        return script.steps.mapIndexed { i, st -> "[$i] ${st.session}: ${st.sql} -> ${outcome[i]}" }
    }

    private fun pidOf(c: Connection): Int = c.createStatement().use { st -> st.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }

    /** Runs [sql] and renders the outcome: `rows [..]`, `count n` or `error SQLSTATE`. */
    /** Server-prepared statements reused by `@prepared` steps, per connection and text. */
    private val prepared = java.util.concurrent.ConcurrentHashMap<Pair<Connection, String>, java.sql.PreparedStatement>()

    /** `@prepared <sql>`: runs the statement through a `PreparedStatement` that is kept (and prepared on the server at once) and reused by later `@prepared` steps with the same text. */
    private fun executePrepared(c: Connection, sql: String, cache: MutableMap<Pair<Connection, String>, java.sql.PreparedStatement>): String {
        val ps = cache.getOrPut(c to sql) {
            c.prepareStatement(sql).also { p -> val k = Class.forName("org.postgresql.PGStatement"); k.getMethod("setPrepareThreshold", Int::class.javaPrimitiveType).invoke(p.unwrap(k), 1) }
        }
        return if (ps.execute()) ps.resultSet.use { rs -> val n = rs.metaData.columnCount; val rows = ArrayList<String>(); while (rs.next()) rows += (1..n).joinToString(",") { rs.getString(it) ?: "<null>" }; "rows $rows" } else "count ${ps.updateCount}"
    }

    private fun execute(c: Connection, cache: MutableMap<Pair<Connection, String>, java.sql.PreparedStatement>, sql: String, pids: Map<String, Int>): String = try {
        if (sql.startsWith("@prepared ")) executePrepared(c, sql.removePrefix("@prepared "), cache)
        else if (sql == "@notifications") collectNotifications(c, pids) else c.createStatement().use { st ->
            if (st.execute(sql)) st.resultSet.use { rs -> val n = rs.metaData.columnCount; val rows = ArrayList<String>(); while (rs.next()) rows += (1..n).joinToString(",") { rs.getString(it) ?: "<null>" }; "rows $rows" }
            else "count ${st.updateCount}"
        }
    } catch (e: SQLException) { "error ${e.sqlState}" }

    /**
     * The `@notifications` step: what the session has been sent by `NOTIFY`, in arrival order, as `channel:payload from <session>`. It waits briefly for the first one
     * (Postgres wakes listeners asynchronously) and then drains; an empty result is reported as `notifications []` after the same wait.
     */
    private fun collectNotifications(c: Connection, pids: Map<String, Int>): String {
        // pgjdbc is reached by reflection so the testkit itself needs no driver dependency
        val iface = Class.forName("org.postgresql.PGConnection"); val pg = c.unwrap(iface)
        val get = iface.getMethod("getNotifications", Int::class.javaPrimitiveType)
        val out = ArrayList<String>()
        fun poll(ms: Int): Array<*>? = get.invoke(pg, ms) as? Array<*>
        var ns = poll(150)
        while (ns != null && ns.isNotEmpty()) {
            for (n in ns) {
                val k = n!!.javaClass.interfaces.first { it.name == "org.postgresql.PGNotification" }
                val name = k.getMethod("getName").invoke(n); val param = k.getMethod("getParameter").invoke(n); val pid = k.getMethod("getPID").invoke(n) as Int
                out += "$name:$param from ${pids.entries.firstOrNull { it.value == pid }?.key ?: "other"}"
            }
            ns = poll(30)
        }
        return "notifications $out"
    }

    /** Polls until every pending step is finished or stably blocked (or, if blocked sessions form a cycle, until the server breaks it). */
    private fun settle(observer: Connection, pending: MutableList<Pending>, outcome: MutableMap<Int, String>) {
        val deadline = System.nanoTime() + stuckAfterMs * 1_000_000
        var lastShape: String? = null; var sameCount = 0
        while (true) {
            // pass 1: collect every completion first; a completion can release others, so nothing is judged "blocked" in the same pass
            var completedAny = false
            val it = pending.iterator()
            while (it.hasNext()) {
                val p = it.next()
                if (p.future.isDone) {
                    val r = try { p.future.get() } catch (e: ExecutionException) { "error ${e.cause?.message}" }
                    outcome[p.index] = if (p.announcedBlocked) "BLOCKED, then $r" else r
                    it.remove(); completedAny = true
                }
            }
            // pass 2 (only when pass 1 found nothing new): everything left is either blocked on a live holder, or still running / about to wake
            var settled = !completedAny
            if (!completedAny) for (p in pending) { if (blockedOnLiveHolder(observer, p.pid)) p.announcedBlocked = true else settled = false }
            // a set of sessions waiting on each other in a cycle is not stable: the server will break it after its deadlock timeout, so keep polling
            if (settled && pending.isNotEmpty() && waitCycleAmong(observer, pending.map { it.pid })) settled = false
            // an apparently stable state must stay identical over consecutive polls: Postgres changes the wait graph in steps when it breaks a deadlock
            if (settled) {
                val shape = pending.joinToString(",") { it.index.toString() } + "|" + waitShape(observer)
                if (shape == lastShape) sameCount++ else { lastShape = shape; sameCount = 0 }
                if (sameCount >= 3) return
                settled = false
            } else lastShape = null
            check(System.nanoTime() < deadline) { "a step neither finished nor blocked within ${stuckAfterMs} ms: ${pending.map { "${it.step.session}: ${it.step.sql}" }}" }
            if (!completedAny) Thread.sleep(1)
        }
    }

    /**
     * True if backend [pid] is waiting for a transaction that is still running: some other session holds the lock on the id it waits on (a top-level
     * or a sub-transaction id) and is in a transaction (`xact_start` is cleared when the transaction ends, visible no later than the end of the ending statement).
     */
    private fun blockedOnLiveHolder(observer: Connection, pid: Int): Boolean = waitingForSafeSnapshot(observer, pid) || blockedOnLock(observer, pid)

    /** A deferrable transaction waiting for a safe snapshot shows no lock, only the wait event. */
    private fun waitingForSafeSnapshot(observer: Connection, pid: Int): Boolean = observer.createStatement().use { st -> st.executeQuery("select exists (select 1 from pg_stat_activity where pid = $pid and wait_event = 'SafeSnapshot')").use { it.next(); it.getBoolean(1) } }

    private fun blockedOnLock(observer: Connection, pid: Int): Boolean =
        observer.createStatement().use { st ->
            st.executeQuery("select exists (select 1 from pg_locks w where w.pid = $pid and not w.granted and (" +
                // waiting for a transaction that is still running ...
                "(w.locktype = 'transactionid' and exists (select 1 from pg_locks h join pg_stat_activity s on s.pid = h.pid where h.locktype = 'transactionid' and h.transactionid::text = w.transactionid::text and h.granted and h.pid <> w.pid and s.xact_start is not null)) or " +
                // ... or queued behind another waiter that holds the row's tuple lock (Postgres serves row-lock waiters in arrival order)
                // ... or waiting for a table lock while another session holds a lock on the same relation (a waiting request always conflicts with something held or queued ahead)
                "(w.locktype = 'relation' and exists (select 1 from pg_locks g where g.locktype = 'relation' and g.granted and g.pid <> w.pid and g.database is not distinct from w.database and g.relation = w.relation)) or " +
                "(w.locktype = 'advisory' and exists (select 1 from pg_locks g where g.locktype = 'advisory' and g.granted and g.pid <> w.pid and g.classid = w.classid and g.objid = w.objid and g.objsubid = w.objsubid)) or " +
                "(w.locktype = 'tuple' and exists (select 1 from pg_locks g where g.locktype = 'tuple' and g.granted and g.pid <> w.pid and g.database is not distinct from w.database and g.relation is not distinct from w.relation and g.page is not distinct from w.page and g.tuple is not distinct from w.tuple))))").use { it.next(); it.getBoolean(1) }
        }

    /** True if some of the [pids] are part of a cycle of sessions waiting for one another (edges read from `pg_locks`/`pg_stat_activity`). */
    private fun waitCycleAmong(observer: Connection, pids: List<Int>): Boolean {
        val edges = HashMap<Int, MutableSet<Int>>()
        observer.createStatement().use { st ->
            st.executeQuery("select w.pid, coalesce((select h.pid from pg_locks h join pg_stat_activity s on s.pid = h.pid where h.locktype = 'transactionid' and h.transactionid::text = w.transactionid::text and h.granted and h.pid <> w.pid and s.xact_start is not null limit 1), 0) from pg_locks w where not w.granted and w.locktype = 'transactionid' " +
                "union all select w.pid, g.pid from pg_locks w join pg_locks g on g.locktype = 'advisory' and g.granted and g.pid <> w.pid and g.classid = w.classid and g.objid = w.objid and g.objsubid = w.objsubid where not w.granted and w.locktype = 'advisory' " +
                "union all select w.pid, g.pid from pg_locks w join pg_locks g on g.locktype = 'tuple' and g.granted and g.pid <> w.pid and g.database is not distinct from w.database and g.relation is not distinct from w.relation " +
                "and g.page is not distinct from w.page and g.tuple is not distinct from w.tuple where not w.granted and w.locktype = 'tuple'").use { rs -> while (rs.next()) edges.getOrPut(rs.getInt(1)) { HashSet() } += rs.getInt(2) }
        }
        fun reaches(from: Int, target: Int, seen: MutableSet<Int>): Boolean = edges[from].orEmpty().any { it == target || (seen.add(it) && reaches(it, target, seen)) }
        return pids.any { reaches(it, it, HashSet()) }
    }

    /** The current wait graph as a comparable string (waiting pid, kind, waited-for lock), read in one statement so it is internally consistent. */
    private fun waitShape(observer: Connection): String = observer.createStatement().use { st ->
        st.executeQuery("select w.pid, w.locktype, coalesce(w.transactionid::text, w.relation::text || '/' || w.page::text || '/' || w.tuple::text, w.classid::text || '/' || w.objid::text || '/' || w.objsubid::text), w.granted from pg_locks w where not w.granted and w.locktype in ('transactionid', 'tuple', 'advisory') order by 1, 2, 3").use { rs ->
            val sb = StringBuilder(); while (rs.next()) sb.append(rs.getInt(1)).append(':').append(rs.getString(2)).append(':').append(rs.getString(3)).append(';'); sb.toString()
        }
    }
}
