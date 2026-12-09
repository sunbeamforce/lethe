// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.TransactionManager
import com.sunbeamforce.lethe.engine.types.PgException

/** An advisory lock key: one bigint, or two int4 (separate key spaces, as in Postgres). */
internal data class AdvisoryKey(val a: Long, val b: Long, val twoInts: Boolean) {
    /** The `classid`, `objid` and `objsubid` columns `pg_locks` shows for it. */
    val classId: Long get() = if (twoInts) a and 0xFFFFFFFFL else (a ushr 32) and 0xFFFFFFFFL
    val objId: Long get() = if (twoInts) b and 0xFFFFFFFFL else a and 0xFFFFFFFFL
    val objSubId: Int get() = if (twoInts) 2 else 1
    companion object {
        fun of(k: Long) = AdvisoryKey(k, 0, false)
        fun of(k1: Int, k2: Int) = AdvisoryKey(k1.toLong(), k2.toLong(), true)
    }
}

/** What a session is currently waiting for in the advisory lock table (for `pg_locks`, `pg_stat_activity` and the deadlock graph). */
internal class AdvisoryWait(val key: AdvisoryKey, val shared: Boolean, val holders: List<Int>)

/**
 * The advisory lock table of one database. Session-level locks stay until unlocked or the session ends; transaction-level locks end with their
 * (sub-)transaction. A session never conflicts with itself, and counts repeated acquisitions of the same lock.
 */
internal class AdvisoryLocks(private val mgr: TransactionManager) {
    class Hold(val pid: Int, val xid: Long, val shared: Boolean) { var count = 1 }

    private val holds = HashMap<AdvisoryKey, MutableList<Hold>>()

    private fun alive(h: Hold) = h.xid == 0L || mgr.statusOf(h.xid) == TransactionManager.Status.ACTIVE

    /** Holders of other sessions that block a request for [key]. */
    private fun blockers(pid: Int, key: AdvisoryKey, shared: Boolean): List<Hold> = holds[key].orEmpty().filter { it.pid != pid && alive(it) && !(shared && it.shared) }

    /**
     * Takes the lock for [s] (at transaction level when [xid] is not 0). With [wait] it blocks until free (honouring `lock_timeout`, and checking for a
     * deadlock once after `deadlock_timeout`); otherwise it answers whether it was free.
     */
    fun acquire(s: EngineSession, key: AdvisoryKey, shared: Boolean, xid: Long, wait: Boolean): Boolean {
        val timeoutMs = s.lockTimeoutMs
        val start = System.nanoTime(); var checked = false
        synchronized(this) {
            try {
                while (true) {
                    val b = blockers(s.pid, key, shared)
                    if (b.isEmpty()) {
                        val list = holds.getOrPut(key) { ArrayList() }
                        val mine = list.firstOrNull { it.pid == s.pid && it.xid == xid && it.shared == shared && alive(it) }
                        if (mine != null) mine.count++ else list += Hold(s.pid, xid, shared)
                        return true
                    }
                    if (!wait) return false
                    s.advisoryWait = AdvisoryWait(key, shared, b.map { it.pid }.distinct())
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    val left = if (timeoutMs > 0) timeoutMs - elapsed else Long.MAX_VALUE
                    if (left <= 0) throw PgException("55P03", "canceling statement due to lock timeout")
                    val dl = s.deadlockTimeoutMs
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") (this as Object).wait(minOf(left, 50L))      // short slices so a cancel or statement_timeout is noticed
                    s.checkCancel()
                    if (!checked && (System.nanoTime() - start) / 1_000_000 >= dl) { checked = true; s.checkDeadlock() }
                }
            } finally { s.advisoryWait = null }
        }
        @Suppress("UNREACHABLE_CODE") return false
    }

    /** Releases one session-level hold; false if the session holds none (Postgres warns and answers false). */
    @Synchronized fun release(pid: Int, key: AdvisoryKey, shared: Boolean): Boolean {
        val list = holds[key] ?: return false
        val h = list.firstOrNull { it.pid == pid && it.xid == 0L && it.shared == shared } ?: return false
        if (--h.count == 0) list.remove(h)
        if (list.isEmpty()) holds.remove(key)
        wakeAll(); return true
    }

    @Synchronized fun releaseAllSessionLevel(pid: Int) { removeWhere { it.pid == pid && it.xid == 0L } }

    /** Drops everything a session holds (it disconnected). */
    @Synchronized fun releaseEverything(pid: Int) { removeWhere { it.pid == pid } }

    /** A transaction (and its savepoint levels) ended: its transaction-level locks go. */
    @Synchronized fun transactionEnded(xids: Collection<Long>) { if (xids.isNotEmpty()) removeWhere { it.xid != 0L && it.xid in xids } }

    /** Something that may free a lock happened (a sub-transaction aborted); lets waiters re-check. */
    @Synchronized fun wakeAll() { (this as Object).notifyAll() }

    private fun removeWhere(p: (Hold) -> Boolean) {
        val it = holds.entries.iterator()
        while (it.hasNext()) { val e = it.next(); e.value.removeAll(p); if (e.value.isEmpty()) it.remove() }
        wakeAll()
    }

    /** The granted locks, for `pg_locks`. */
    @Synchronized fun snapshot(): List<Triple<AdvisoryKey, Hold, Boolean>> = holds.flatMap { (k, l) -> l.filter { alive(it) }.map { Triple(k, it, true) } }
}
