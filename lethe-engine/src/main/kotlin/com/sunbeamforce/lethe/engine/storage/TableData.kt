// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.storage

/** Row lock strengths, weakest first; [conflictsWith] is Postgres's row-level lock conflict table. */
internal enum class LockMode {
    KEY_SHARE, SHARE, NO_KEY_UPDATE, UPDATE;
    fun conflictsWith(o: LockMode): Boolean = when (this) { KEY_SHARE -> o == UPDATE; SHARE -> o == NO_KEY_UPDATE || o == UPDATE; NO_KEY_UPDATE -> o != KEY_SHARE; UPDATE -> true }
}

/** One waiter in a row's lock queue; [xid] is the waiting transaction (shown as the thing later waiters are blocked on). */
internal class LockWaiter(@JvmField val xid: Long)

/** A lock held on a row version by transaction (or sub-transaction) [xid]; it stops counting when that transaction ends. */
internal class LockEntry(@JvmField val xid: Long, @JvmField val mode: LockMode)

/**
 * One version of a row. [xmin] created it; [xmax] (0 = none) deleted or replaced it; [next] is the replacement when it was an update,
 * which lets a writer that waited for another transaction follow the row to its newest version (READ COMMITTED re-check).
 */
internal class RowVersion(xmin: Long, values: Array<Any?>) {
    /** The creating transaction; replaced by [TransactionManager.FROZEN] once every snapshot that can still exist sees it as committed (vacuum). */
    @Volatile @JvmField var xmin: Long = xmin
    /** Replaced only by ALTER TABLE (a wider or narrower row), never by DML. */
    @Volatile @JvmField var values: Array<Any?> = values
    @Volatile @JvmField var xmax: Long = 0
    /** Where the layout model (ADR 0016) put this version: page and item, as in `ctid`; -1 and 0 when the model is off. */
    @JvmField var page: Int = -1
    @JvmField var item: Int = 0
    /** The version replaced by a same-page update that changed no indexed column (a HOT update): vacuum leaves its item as a redirect. */
    @JvmField var hotUpdated: Boolean = false
    @Volatile @JvmField var next: RowVersion? = null
    /** How [xmax] holds the row: UPDATE for a delete or key update, NO_KEY_UPDATE for an update that leaves the key columns alone. */
    @Volatile @JvmField var xmaxMode: LockMode = LockMode.UPDATE
    /** Row locks (FOR UPDATE and friends, foreign-key checks) besides the update/delete in [xmax]; replaced as a whole under the table lock. */
    @Volatile @JvmField var lockers: Array<LockEntry> = NO_LOCKS
    /** Sessions waiting for a conflicting lock on this version, oldest first (guarded by the table lock); only the head may take the lock next, so waiters are served in arrival order as in Postgres. */
    @JvmField var waitQueue: java.util.ArrayDeque<LockWaiter>? = null

    /** Visible to [snap]: created by something it sees and not deleted by something it sees. */
    fun visibleTo(snap: Snapshot): Boolean = snap.sees(xmin) && (xmax == 0L || !snap.sees(xmax))
}

/** Append-only heap of row versions. Readers scan a stable prefix without locking; writers append under [lock]. */
internal class TableData {
    private var rows = arrayOfNulls<RowVersion>(16)
    private var size = 0
    val lock = Any()
    /** The pages the server would keep these rows in (ADR 0016); the table sets [sizer] to the tuple size of a row, or leaves it null with `-Dlethe.layout=off`. */
    val layout = HeapLayout()
    @Volatile var sizer: ((Array<Any?>) -> Int)? = null
    /** Index entries made since the table was created, rewritten or vacuumed: one per version that is not a same-page (HOT) successor, dead versions included. */
    @Volatile var indexEntries = 0
    /** A vacuum removes the entries of dead versions: what is left is one per live version. */
    fun resetIndexEntries() = synchronized(lock) { indexEntries = (0 until size).count { rows[it]!!.xmax == 0L } }
    /** Does an update from the first row to the second change a column some index is built on? (Then it is not a HOT update.) */
    @Volatile var indexedChanged: ((Array<Any?>, Array<Any?>) -> Boolean)? = null

    /** Appends [v]; [near] is the version it replaces (an update goes to the same page when it fits). */
    fun append(v: RowVersion, near: RowVersion? = null, pruning: (() -> Pair<TransactionManager, (Long) -> Boolean>)? = null) = synchronized(lock) {
        sizer?.let { f ->
            val len = f(v.values)
            // an update whose page is nearly full first cleans that page (the server does so when it reads the page): versions no snapshot can see give their space back
            if (near != null && near.page >= 0 && pruning != null && !layout.fitsIn(near.page, len) && layout.freeOf(near.page) < HeapLayout.PRUNE_BELOW) {
                val (mgr, seenByAll) = pruning()
                for ((item, owner) in layout.ownersOf(near.page)) {
                    val o = owner as? RowVersion ?: continue
                    val minSt = if (o.xmin == TransactionManager.FROZEN) TransactionManager.Status.COMMITTED else mgr.statusOf(o.xmin)
                    val dead = minSt == TransactionManager.Status.ABORTED || (o.xmax != 0L && mgr.statusOf(o.xmax) == TransactionManager.Status.COMMITTED && seenByAll(o.xmax))
                    if (dead) layout.kill(near.page, item, o.hotUpdated)
                }
                layout.prune(near.page)
            }
            val (pg, it) = layout.place(len, near?.page ?: -1, v); v.page = pg; v.item = it
            val hot = near != null && near.page == pg && indexedChanged?.invoke(near.values, v.values) == false
            if (hot) near!!.hotUpdated = true else indexEntries++ }
        if (size == rows.size) rows = rows.copyOf(size * 2)
        rows[size] = v
        size += 1
    }

    /** Replaces the whole heap (restoring a snapshot); only called while no transaction is running. */
    fun replaceAll(versions: List<RowVersion>) = synchronized(lock) {
        rows = arrayOfNulls(maxOf(16, versions.size * 2))
        layout.reset(); indexEntries = 0
        versions.forEachIndexed { i, v -> rows[i] = v; sizer?.let { f -> val (pg, it) = layout.place(f(v.values), -1, v); v.page = pg; v.item = it; indexEntries++ } }
        size = versions.size; liveAfterVacuum = size
    }

    /** All versions present now (visible or not); callers filter with [RowVersion.visibleTo]. */
    fun scan(): List<RowVersion> = synchronized(lock) { val r = rows; List(size) { r[it]!! } }   // a short copy: safe against a concurrent vacuum swapping the array

    val versionCount: Int get() = synchronized(lock) { size }

    /**
     * Removes versions no snapshot can see any more (created by an aborted transaction, or deleted by one that committed before [horizon], the oldest xid anything
     * still looks at), freezes the creator of old committed versions and forgets aborted deleters, so the transaction table can drop those ids. Returns the removed versions.
     */
    /** Versions that were not deleted when the last [vacuum] ran (the live rows, for the cleanup threshold). */
    @Volatile var liveAfterVacuum = 0

    fun vacuum(mgr: TransactionManager, horizon: Long): List<RowVersion> = synchronized(lock) {
        var kept = 0; val removedVersions = ArrayList<RowVersion>(); val out = arrayOfNulls<RowVersion>(maxOf(16, size))
        for (i in 0 until size) {
            val v = rows[i]!!
            val minSt = if (v.xmin == TransactionManager.FROZEN) TransactionManager.Status.COMMITTED else mgr.statusOf(v.xmin)
            val xmax = v.xmax
            val maxSt = if (xmax == 0L || xmax >= horizon) null else mgr.statusOf(xmax)
            if (minSt == TransactionManager.Status.ABORTED || maxSt == TransactionManager.Status.COMMITTED) { removedVersions += v; if (v.page >= 0) layout.kill(v.page, v.item, v.hotUpdated); continue }
            if (v.xmin != TransactionManager.FROZEN && v.xmin < horizon && minSt == TransactionManager.Status.COMMITTED) v.xmin = TransactionManager.FROZEN
            if (maxSt == TransactionManager.Status.ABORTED) { v.xmax = 0; v.next = null; v.xmaxMode = LockMode.UPDATE }
            out[kept++] = v
        }
        rows = out; size = kept
        liveAfterVacuum = (0 until kept).count { out[it]!!.xmax == 0L }
        removedVersions
    }
}

private val NO_LOCKS = arrayOf<LockEntry>()
