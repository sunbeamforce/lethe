// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.storage

/**
 * A model of the pages PostgreSQL would keep a table's rows in (ADR 0016): which (page, item) a row version has, how many pages the table has, and when
 * a page is full. It stores no data; it assigns each new row version a place and tracks the space used, from the tuple size the server computes
 * (24-byte header, null bitmap, per-column alignment, short varlena headers, 4-byte line pointer, 8-byte maximum alignment, 8168 usable bytes per page).
 *
 * Modelled: appending to the last page and extending the table, an update placed on the page of the old version when it fits, dead space that only
 * [vacuum] gives back (the freed line pointers are reused, lowest first), and the free-space map filled by vacuum. Not modelled: opportunistic page
 * pruning, HOT chains, fillfactor, TOAST compression (a tuple over the 2 kB threshold is sized as if its widest values were out-of-line pointers).
 */
internal class HeapLayout {
    companion object {
        const val PAGE = 8192
        const val PAGE_HEADER = 24
        const val USABLE = PAGE - PAGE_HEADER
        const val LINE_POINTER = 4
        const val TOAST_THRESHOLD = 2032
        private const val HOT = 100_000
        private const val REDIRECT = Int.MAX_VALUE
        /** A line pointer whose tuple was pruned away (its space is free, the pointer stays until vacuum). */
        private const val DEADPTR = -1
        /** A page with less free space than this (a tenth of the page) is cleaned when it is read for an update. */
        const val PRUNE_BELOW = 819
        fun maxAlign(n: Int) = (n + 7) and 7.inv()
        fun align(offset: Int, to: Int) = (offset + to - 1) and (to - 1).inv()
    }

    /** One page: item slots by number (index = item - 1); a slot holds its tuple's size, 0 for unused, -size for dead (reclaimable by vacuum), -(size + HOT) for the dead old version of a same-page (HOT) update, whose slot vacuum turns into a redirect to the new version, and REDIRECT for such a slot. */
    private class Page { val items = ArrayList<Int>(); val owners = ArrayList<Any?>(); var used = 0
        /** True while some slot is unused (so a new tuple needs no new line pointer); kept so a placement does not scan the page. */
        var hasUnused = false
        fun free() = USABLE - used
        /** Space a new tuple of [len] (already maximum-aligned) needs: the tuple and, unless an unused slot exists, a line pointer. */
        fun need(len: Int) = len + if (hasUnused) 0 else LINE_POINTER
    }

    /** Whether the free-space map and visibility map files exist (they add to `pg_table_size`): the map once a table of more than four pages has recorded free space, the visibility map once a VACUUM has run. */
    @Volatile var fsmFork = false; @Volatile var vmFork = false

    private val pages = ArrayList<Page>()
    private var target = -1
    /** The free-space map: for pages whose free space was recorded (when the inserter leaves a page it cannot use any more, and by vacuum), the space in 32-byte steps. */
    private val fsm = java.util.TreeMap<Int, Int>()
    private fun category(free: Int) = (free / 32).coerceAtLeast(0)

    val pageCount: Int @Synchronized get() = pages.size
    val tupleCount: Int @Synchronized get() = pages.sumOf { p -> p.items.count { it in 1 until REDIRECT } }

    /** Places a tuple of [rawLen] bytes (header included, not yet aligned) and returns its (page, item), items counted from 1. [nearPage] is the old version's page for an update. */
    @Synchronized fun place(rawLen: Int, nearPage: Int = -1, owner: Any? = null): Pair<Int, Int> {
        val len = maxAlign(rawLen)
        fun fits(i: Int) = i in pages.indices && pages[i].need(len) <= pages[i].free()
        val page = when {
            nearPage >= 0 && fits(nearPage) -> nearPage
            fits(target) -> target
            else -> {
                // the page the inserter was on cannot take the tuple: its free space is recorded, then the map is asked for another page with enough room
                if (target in pages.indices) { fsm[target] = category(pages[target].free() - (if (pages[target].hasUnused) 0 else LINE_POINTER)); if (pages.size > 4) fsmFork = true }
                val needed = (len + 31) / 32
                var found = -1
                while (true) {
                    val cand = fsm.entries.firstOrNull { it.value >= needed }?.key ?: break
                    if (fits(cand)) { found = cand; break }
                    fsm[cand] = category(pages[cand].free() - (if (pages[cand].hasUnused) 0 else LINE_POINTER))          // the record was stale: correct it and look again
                }
                if (found >= 0) found else { pages += Page(); pages.size - 1 }
            }
        }
        target = page
        val p = pages[page]
        val free = if (p.hasUnused) p.items.indexOfFirst { it == 0 }.also { if (it < 0) p.hasUnused = false } else -1
        val item = if (free >= 0) { p.items[free] = len; p.owners[free] = owner; p.used += len; if (p.hasUnused && p.items.none { it == 0 }) p.hasUnused = false; free } else { p.items += len; p.owners += owner; p.used += len + LINE_POINTER; p.items.size - 1 }
        return page to item + 1
    }

    /** The tuple at ([page], [item]) is dead (deleted or replaced): its space stays taken until [vacuum]. */
    @Synchronized fun kill(page: Int, item: Int, hot: Boolean = false) { val p = pages.getOrNull(page) ?: return; val i = item - 1; if (i in p.items.indices && p.items[i] in 1 until REDIRECT) p.items[i] = -(p.items[i] + if (hot) HOT else 0) }

    fun fitsIn(page: Int, rawLen: Int): Boolean = synchronized(this) { val p = pages.getOrNull(page) ?: return false; p.need(maxAlign(rawLen)) <= p.free() }
    fun freeOf(page: Int): Int = synchronized(this) { pages.getOrNull(page)?.free() ?: 0 }
    /** The tuples on [page] that are still counted as alive (a pruning pass decides which of them nobody can see any more). */
    fun ownersOf(page: Int): List<Pair<Int, Any?>> = synchronized(this) { val p = pages.getOrNull(page) ?: return emptyList(); p.items.indices.filter { p.items[it] in 1 until REDIRECT }.map { (it + 1) to p.owners[it] } }
    /** Page pruning: the space of dead tuples is given back at once, their line pointers stay (a dead old version of a same-page update becomes a redirect). */
    @Synchronized fun prune(page: Int) {
        val p = pages.getOrNull(page) ?: return
        for (i in p.items.indices) { val v = p.items[i]; if (v < -1) { val s = -v; if (s >= HOT) { p.used -= s - HOT; p.items[i] = REDIRECT } else { p.used -= s; p.items[i] = DEADPTR } } }
    }

    /** The tuple was never there (its transaction aborted before anybody could see it and nothing else happened): the space is dead like any other. */
    @Synchronized fun abandon(page: Int, item: Int) = kill(page, item)

    /** Reclaims the dead tuples: their space and line pointers become reusable and the pages with space are remembered (the free-space map). */
    @Synchronized fun vacuum() {
        if (pages.isNotEmpty()) vmFork = true
        if (pages.size > 4) fsmFork = true
        for ((n, p) in pages.withIndex()) {
            var freed = false
            for (i in p.items.indices) if (p.items[i] == DEADPTR) { p.items[i] = 0; p.owners[i] = null; p.hasUnused = true; freed = true } else if (p.items[i] < 0) { val v = -p.items[i]; p.owners[i] = null; if (v >= HOT) { p.used -= v - HOT; p.items[i] = REDIRECT } else { p.used -= v; p.items[i] = 0; p.hasUnused = true }; freed = true }
            // trailing unused slots are cut off (the page's line pointer array shrinks)
            while (p.items.isNotEmpty() && p.items.last() == 0) { p.items.removeAt(p.items.size - 1); p.owners.removeAt(p.owners.size - 1); p.used -= LINE_POINTER }
            p.hasUnused = p.items.any { it == 0 }
            fsm[n] = category(p.free() - (if (p.hasUnused) 0 else LINE_POINTER))
        }
        while (pages.isNotEmpty() && pages.last().items.isEmpty()) { fsm.remove(pages.size - 1); pages.removeAt(pages.size - 1) }
        target = -1          // vacuum invalidates the cached target page: the next insert asks the free-space map
    }

    /** `TRUNCATE`, `VACUUM FULL`, `CLUSTER` and table-rewriting `ALTER TABLE` start the table over. */
    @Synchronized fun reset() { pages.clear(); fsm.clear(); target = -1; fsmFork = false; vmFork = false }
}
