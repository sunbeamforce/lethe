// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.TransactionManager
import com.sunbeamforce.lethe.engine.types.PgException

/** The eight table lock modes of PostgreSQL, weakest first. [pgName] is what `pg_locks.mode` shows. */
internal enum class LockMode(val pgName: String, val sqlName: String) {
    ACCESS_SHARE("AccessShareLock", "ACCESS SHARE"), ROW_SHARE("RowShareLock", "ROW SHARE"), ROW_EXCLUSIVE("RowExclusiveLock", "ROW EXCLUSIVE"),
    SHARE_UPDATE_EXCLUSIVE("ShareUpdateExclusiveLock", "SHARE UPDATE EXCLUSIVE"), SHARE("ShareLock", "SHARE"), SHARE_ROW_EXCLUSIVE("ShareRowExclusiveLock", "SHARE ROW EXCLUSIVE"),
    EXCLUSIVE("ExclusiveLock", "EXCLUSIVE"), ACCESS_EXCLUSIVE("AccessExclusiveLock", "ACCESS EXCLUSIVE");

    /** True if a lock in this mode cannot be held by one session while another holds [other] (the documented conflict table). */
    fun conflictsWith(other: LockMode): Boolean = (CONFLICTS[ordinal] shr other.ordinal) and 1 == 1

    companion object {
        private fun mask(vararg m: LockMode) = m.fold(0) { a, x -> a or (1 shl x.ordinal) }
        private val CONFLICTS: IntArray = run {
            val e = ACCESS_EXCLUSIVE
            intArrayOf(
                mask(e),                                                                                                  // ACCESS SHARE
                mask(EXCLUSIVE, e),                                                                                       // ROW SHARE
                mask(SHARE, SHARE_ROW_EXCLUSIVE, EXCLUSIVE, e),                                                           // ROW EXCLUSIVE
                mask(SHARE_UPDATE_EXCLUSIVE, SHARE, SHARE_ROW_EXCLUSIVE, EXCLUSIVE, e),                                   // SHARE UPDATE EXCLUSIVE
                mask(ROW_EXCLUSIVE, SHARE_UPDATE_EXCLUSIVE, SHARE_ROW_EXCLUSIVE, EXCLUSIVE, e),                           // SHARE
                mask(ROW_EXCLUSIVE, SHARE_UPDATE_EXCLUSIVE, SHARE, SHARE_ROW_EXCLUSIVE, EXCLUSIVE, e),                    // SHARE ROW EXCLUSIVE
                mask(ROW_SHARE, ROW_EXCLUSIVE, SHARE_UPDATE_EXCLUSIVE, SHARE, SHARE_ROW_EXCLUSIVE, EXCLUSIVE, e),         // EXCLUSIVE
                mask(*values()),                                                                                          // ACCESS EXCLUSIVE
            )
        }
        fun ofSql(text: String): LockMode? = values().firstOrNull { it.sqlName == text.uppercase().replace(Regex("\\s+"), " ") }
    }
}

/** What a session waits for in the table lock table (for `pg_locks`, `pg_stat_activity` and the deadlock graph). */
internal class TableWait(val relation: Long, val mode: LockMode, val holders: List<Int>)

/**
 * The table lock table of one database: who holds which [LockMode] on which relation (by oid), held until the end of the (sub-)transaction that took it.
 * Requests that conflict with another session's lock wait; requests queue in arrival order, and a request also waits behind an earlier waiter it
 * conflicts with, unless the session already holds a lock that conflicts with that waiter (it would deadlock the waiter anyway).
 */
internal class TableLocks(private val mgr: TransactionManager) {
    class Hold(val pid: Int, val xid: Long, val mode: LockMode, val shadow: Boolean = false)
    private class Waiter(val pid: Int, val mode: LockMode)

    private val holds = HashMap<Long, MutableList<Hold>>()
    private data class Key(val rel: Long, val pid: Int, val xid: Long, val mode: LockMode)
    /** Granted (relation, session, transaction, mode) combinations, so asking again for a lock already held is a hash lookup. */
    private val heldKeys = HashSet<Key>()
    /** Per relation: how many granted or waiting requests are in a mode above ROW EXCLUSIVE. While there are none, the three weak modes cannot conflict with anything and are granted at once. */
    private val strongCount = HashMap<Long, Int>()
    private fun strong(m: LockMode) = m.ordinal > LockMode.ROW_EXCLUSIVE.ordinal
    private val queues = HashMap<Long, MutableList<Waiter>>()

    private fun alive(h: Hold) = mgr.statusOf(h.xid) == TransactionManager.Status.ACTIVE

    private fun blockers(pid: Int, rel: Long, mode: LockMode, me: Waiter?): List<Int> {
        val held = holds[rel].orEmpty().filter { alive(it) && !it.shadow }
        val out = LinkedHashSet<Int>()
        for (h in held) if (h.pid != pid && h.mode.conflictsWith(mode)) out += h.pid
        val q = queues[rel].orEmpty()
        for (w in q) {
            if (w === me) break
            if (w.pid == pid || !w.mode.conflictsWith(mode)) continue
            if (held.any { it.pid == pid && it.mode.conflictsWith(w.mode) }) continue         // already holding something the earlier waiter needs: no point queueing behind it
            out += w.pid
        }
        return out.toList()
    }

    /** Takes [mode] on [rel] for [s] until transaction [xid] ends; waits while others hold or queue for a conflicting mode (`lock_timeout`, deadlock check after `deadlock_timeout`). */
    fun acquire(s: EngineSession, rel: Long, mode: LockMode, xid: Long, wait: Boolean = true): Boolean {
        synchronized(this) {
            if (Key(rel, s.pid, xid, mode) in heldKeys) return true
            if (!strong(mode) && (strongCount[rel] ?: 0) == 0 && queues[rel] == null) { grant(s.pid, rel, mode, xid); return true }          // nothing strong around: the weak modes never conflict
            if (blockers(s.pid, rel, mode, null).isEmpty()) { grant(s.pid, rel, mode, xid); return true }
            if (!wait) return false
        }
        val w = Waiter(s.pid, mode)
        val start = System.nanoTime(); var checked = false
        synchronized(this) {
            queues.getOrPut(rel) { ArrayList() } += w
            if (strong(mode)) strongCount.merge(rel, 1, Int::plus)
            try {
                while (true) {
                    val b = blockers(s.pid, rel, mode, w)
                    if (b.isEmpty()) { grant(s.pid, rel, mode, xid); return true }
                    s.tableWait = TableWait(rel, mode, b)
                    val left = if (s.lockTimeoutMs > 0) s.lockTimeoutMs - (System.nanoTime() - start) / 1_000_000 else Long.MAX_VALUE
                    if (left <= 0) throw PgException("55P03", "canceling statement due to lock timeout")
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") (this as Object).wait(minOf(left, 50L))
                    s.checkCancel()
                    if (!checked && (System.nanoTime() - start) / 1_000_000 >= s.deadlockTimeoutMs) { checked = true; s.checkDeadlock() }
                }
            } finally {
                s.tableWait = null
                queues[rel]?.let { it.remove(w); if (it.isEmpty()) queues.remove(rel) }
                if (strong(mode)) strongCount.merge(rel, -1) { a, b -> (a + b).takeIf { it > 0 } }
                (this as Object).notifyAll()
            }
        }
        @Suppress("UNREACHABLE_CODE") return false
    }

    /** Records locks on a table's indexes: `pg_locks` lists them next to the table's own lock, but they never make anybody wait (the table lock already does). */
    @Synchronized fun noteIndexLocks(pid: Int, xid: Long, rels: List<Long>, mode: LockMode) {
        for (r in rels) { val l = holds.getOrPut(r) { ArrayList() }; if (l.none { it.pid == pid && it.xid == xid && it.mode == mode }) l += Hold(pid, xid, mode, shadow = true) }
    }

    private fun grant(pid: Int, rel: Long, mode: LockMode, xid: Long) { holds.getOrPut(rel) { ArrayList() } += Hold(pid, xid, mode); heldKeys += Key(rel, pid, xid, mode); if (strong(mode)) strongCount.merge(rel, 1, Int::plus) }

    /** A transaction (and its savepoint levels) ended: its locks go and waiters re-check. */
    @Synchronized fun transactionEnded(xids: Collection<Long>) {
        if (xids.isEmpty()) return
        removeWhere { it.xid in xids }
    }

    /** The session disconnected. */
    @Synchronized fun releaseEverything(pid: Int) = removeWhere { it.pid == pid }

    @Synchronized fun wakeAll() { (this as Object).notifyAll() }

    /** A table was dropped: nobody holds locks on it any more. */
    @Synchronized fun forget(rel: Long) { holds.remove(rel)?.forEach { h -> heldKeys.remove(Key(rel, h.pid, h.xid, h.mode)) }; strongCount.remove(rel); wakeAll() }

    private fun removeWhere(p: (Hold) -> Boolean) {
        val it = holds.entries.iterator()
        while (it.hasNext()) { val e = it.next()
            for (h in e.value) if (p(h) && !h.shadow) { heldKeys.remove(Key(e.key, h.pid, h.xid, h.mode)); if (strong(h.mode)) strongCount.merge(e.key, -1) { a, b -> (a + b).takeIf { it > 0 } } }
            e.value.removeAll(p); if (e.value.isEmpty()) it.remove() }
        wakeAll()
    }

    /** The granted locks, for `pg_locks`. */
    @Synchronized fun snapshot(): List<Pair<Long, Hold>> = holds.flatMap { (r, l) -> l.filter { alive(it) }.map { r to it } }
}
