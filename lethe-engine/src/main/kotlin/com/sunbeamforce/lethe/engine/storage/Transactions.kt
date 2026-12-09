// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.storage

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Transaction ids and their fate, shared by every connection to one database. READ COMMITTED: each statement takes a [Snapshot] and
 * sees what was committed before it began plus the transaction's own earlier work. Ids start at 3 (0 = none, 1 = frozen/bootstrap).
 */
internal class TransactionManager {
    enum class Status { ACTIVE, COMMITTED, ABORTED }

    private val lock = ReentrantLock()
    private val ended = lock.newCondition()
    private var nextXid = 3L
    private val status = HashMap<Long, Status>()
    private val active = LinkedHashSet<Long>()

    private val topOf = HashMap<Long, Long>()

    /** Starts a transaction, or a sub-transaction of [parent] (a savepoint level); a sub-transaction answers to its top-level id for waiting purposes. */
    fun begin(parent: Long? = null): Long = lock.withLock { val x = nextXid++; status[x] = Status.ACTIVE; active += x; if (parent != null) topOf[x] = topOf[parent] ?: parent; x }

    /** The top-level transaction id that [xid] belongs to (itself for a top-level id). */
    fun top(xid: Long): Long = lock.withLock { topOf[xid] ?: xid }

    fun hasActive(): Boolean = lock.withLock { active.isNotEmpty() }

    fun commit(xid: Long) = finish(listOf(xid), Status.COMMITTED)
    fun abort(xid: Long) = finish(listOf(xid), Status.ABORTED)
    /** Ends a transaction and all its sub-transactions in one step, so no snapshot sees some of them committed and others not. */
    fun commitAll(xids: Collection<Long>) = finish(xids, Status.COMMITTED)
    fun abortAll(xids: Collection<Long>) = finish(xids, Status.ABORTED)

    private fun finish(xids: Collection<Long>, s: Status) = lock.withLock { for (x in xids) { status[x] = s; active -= x }; ended.signalAll() }

    fun statusOf(xid: Long): Status = if (xid == FROZEN) Status.COMMITTED else lock.withLock { status[xid] ?: Status.ABORTED }

    fun snapshot(own: Collection<Long>): Snapshot = lock.withLock { Snapshot(nextXid, HashSet(active), own.toSet(), this) }

    /** Wakes every waiter so it re-checks its own stop condition (a cancelled statement). */
    fun wakeAll() = lock.withLock { ended.signalAll() }

    /**
     * Calls [set] with the oldest transaction id a snapshot taken from now on can still treat as running, atomically with respect to [horizon]: a statement
     * publishes this before it reads anything, so the vacuum never removes a version the statement may still need.
     */
    fun pin(set: (Long) -> Unit) = lock.withLock { set(active.minOrNull() ?: nextXid) }

    /** The oldest transaction id anything can still be looking at: the oldest running transaction, or a lower value pinned by a statement or a repeatable-read transaction ([pins] reads them). */
    fun horizon(pins: () -> Collection<Long>): Long = lock.withLock { var h = active.minOrNull() ?: nextXid; for (p in pins()) if (p != 0L && p < h) h = p; h }

    /** Forgets the fate of transactions older than [h]: their effects were frozen into the versions (or the versions removed), so nothing asks about them again. */
    fun forgetBelow(h: Long) = lock.withLock { status.keys.removeIf { it < h }; topOf.keys.removeIf { it < h } }

    /** How many transaction ids the manager still tracks (for tests: it must stay bounded). */
    val trackedXids: Int get() = lock.withLock { status.size }

    /** Blocks until [xid] has committed or aborted (a row write wait); false if [timeoutMs] (> 0) passed first. */
    fun awaitEnd(xid: Long, timeoutMs: Long = 0, interrupted: () -> Boolean = { false }): Boolean = lock.withLock {
        val deadline = if (timeoutMs > 0) System.nanoTime() + timeoutMs * 1_000_000 else Long.MAX_VALUE
        while (status[xid] == Status.ACTIVE) {
            if (interrupted()) return false
            if (timeoutMs > 0) { val left = deadline - System.nanoTime(); if (left <= 0) return false; ended.awaitNanos(left) } else ended.await()
        }
        true
    }

    companion object { const val FROZEN = 1L }
}

/** What one statement may see: transactions that had committed when it began, and the transaction's own work. */
internal class Snapshot(private val xmax: Long, private val activeAtStart: Set<Long>, private val own: Set<Long>, private val mgr: TransactionManager) {
    /** The same view of other transactions with a different set of this transaction's own ids (a repeatable-read transaction keeps one view but its savepoint levels change). */
    fun withOwn(own: Collection<Long>) = Snapshot(xmax, activeAtStart, own.toSet(), mgr)

    /** True if the effects of [xid] are visible. */
    fun sees(xid: Long): Boolean = when {
        xid == 0L -> false
        xid in own -> true
        xid >= xmax || xid in activeAtStart -> false
        else -> mgr.statusOf(xid) == TransactionManager.Status.COMMITTED
    }
}
