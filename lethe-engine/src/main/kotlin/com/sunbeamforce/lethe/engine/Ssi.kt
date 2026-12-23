// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.types.TypeSupport
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * Serializable snapshot isolation (M7 stage 5): the predicate locks a serializable transaction takes (relation, page and tuple granularity, promoted the
 * way the server promotes them) and, built on them, the read/write dependencies between concurrent transactions. The locks a statement takes follow the
 * access path the planner chooses for it (a sequential scan locks the relation, an index scan the index page and the tuples it returns).
 */
internal class Ssi(private val db: Database) {
    sealed class Target { abstract val rel: Long
        data class Relation(override val rel: Long) : Target()
        data class Page(override val rel: Long, val page: Int) : Target()
        data class Tuple(override val rel: Long, val page: Int, val item: Int) : Target() }

    /** One serializable transaction's predicate locks. */
    class SXact(val pid: Int, val topXid: Long, val snapSeq: Long, val readOnly: Boolean) {
        val locks = LinkedHashSet<Target>()
        /** When each lock was taken (a counter): the server lists the holders of a lock in the order they took it, and which of two doomed candidates is chosen can depend on that order. */
        val taken = HashMap<Target, Long>()
        fun holds(t: Target) = t in locks
        /** Transactions that read what this one wrote (reader -> this), and ones this one read around (this -> writer): the read/write dependencies. */
        val inConf = LinkedHashSet<SXact>(); val outConf = LinkedHashSet<SXact>()
        @Volatile var committed = false; @Volatile var commitSeq = 0L; @Volatile var doomed = false
    }

    private val commitCounter = java.util.concurrent.atomic.AtomicLong()
    private var lockClock = 0L
    private fun take(x: SXact, tg: Target) { x.locks += tg; x.taken[tg] = ++lockClock }
    private val retained = ArrayList<SXact>()          // committed transactions whose locks and edges still matter to overlapping ones
    private val byTop = java.util.concurrent.ConcurrentHashMap<Long, SXact>()

    private val active = java.util.concurrent.ConcurrentHashMap<Int, SXact>()

    fun begin(pid: Int, topXid: Long = 0L, readOnly: Boolean = false): SXact = active.computeIfAbsent(pid) { SXact(pid, topXid, commitCounter.get(), readOnly).also { x -> if (topXid != 0L) byTop[topXid] = x } }
    /** The transaction ended without committing (rollback or disconnect): it leaves no locks and no dependencies. */
    fun end(pid: Int) { val x = active.remove(pid) ?: return; if (!x.committed) discard(x) }
    @Synchronized private fun discard(x: SXact) { byTop.remove(x.topXid); for (o in x.inConf) o.outConf.remove(x); for (o in x.outConf) o.inConf.remove(x); x.inConf.clear(); x.outConf.clear(); x.locks.clear() }
    fun current(pid: Int): SXact? = active[pid]

    private fun maxPerPage() = (System.getProperty("lethe.ssi.maxPerPage")?.toIntOrNull() ?: 2)
    private fun maxPerRelation() = (System.getProperty("lethe.ssi.maxPerRelation")?.toIntOrNull() ?: 32)

    @Synchronized fun lockRelation(x: SXact, rel: Long) {
        if (x.holds(Target.Relation(rel))) return
        x.locks.removeIf { it.rel == rel }
        take(x, Target.Relation(rel))
    }

    @Synchronized fun lockPage(x: SXact, rel: Long, page: Int) {
        if (x.holds(Target.Relation(rel)) || x.holds(Target.Page(rel, page))) return
        x.locks.removeIf { it is Target.Tuple && it.rel == rel && it.page == page }
        take(x, Target.Page(rel, page))
        if (x.locks.count { it is Target.Page && it.rel == rel } > maxPerRelation()) lockRelation(x, rel)
    }

    @Synchronized fun lockTuple(x: SXact, rel: Long, page: Int, item: Int) {
        if (x.holds(Target.Relation(rel)) || x.holds(Target.Page(rel, page)) || x.holds(Target.Tuple(rel, page, item))) return
        take(x, Target.Tuple(rel, page, item))
        if (x.locks.count { it is Target.Tuple && it.rel == rel && it.page == page } > maxPerPage()) lockPage(x, rel, page)
    }

    /** The granted predicate locks, for `pg_locks`. */
    @Synchronized fun snapshot(): List<Pair<Int, Target>> = active.values.flatMap { x -> x.locks.map { x.pid to it } }

    private fun fail(reason: String): Nothing = throw com.sunbeamforce.lethe.engine.types.PgException("40001", "could not serialize access due to read/write dependencies among transactions").also { it.detail = "Reason code: $reason."; it.hint = "The transaction might succeed if retried." }

    // ---- dependencies -----------------------------------------------------------------------------------------------------------

    private fun overlap(r: SXact, w: SXact) = !(r.committed && r.commitSeq <= w.snapSeq) && !(w.committed && w.commitSeq <= r.snapSeq)

    /** [me] (a reader) did not see what [writer] wrote or deletes: reader -> writer. */
    @Synchronized private fun flag(me: SXact, reader: SXact, writer: SXact, during: String) {
        if (System.getProperty("lethe.ssi.debug") != null) System.err.println("SSI flag ${reader.pid}(${reader.topXid}) -> ${writer.pid}(${writer.topXid}) by ${me.pid} $during")
        if (reader === writer || reader.outConf.contains(writer)) return
        if (!overlap(reader, writer)) return
        reader.outConf += writer; writer.inConf += reader
        var failure = false
        if (writer.committed && writer.outConf.any { it.committed && it.commitSeq < writer.commitSeq }) failure = true
        if (!failure) for (t2 in writer.outConf) if (t2.committed && (!reader.committed || t2.commitSeq <= reader.commitSeq) && (!writer.committed || t2.commitSeq <= writer.commitSeq) && (!reader.readOnly || t2.commitSeq <= reader.snapSeq)) { failure = true; break }
        if (!failure && writer.committed) for (t0 in reader.inConf) if (!t0.doomed && (!t0.committed || t0.commitSeq >= writer.commitSeq) && (!t0.readOnly || t0.snapSeq >= writer.commitSeq)) { failure = true; break }
        if (!failure) return
        when {
            me === writer -> fail("Canceled on identification as a pivot, during write")
            writer.committed -> if (me === reader) fail("Canceled on conflict out to pivot ${writer.topXid}, during read") else reader.doomed = true
            else -> writer.doomed = true
        }
    }

    private fun holders(target: Target): List<SXact> = (active.values + retained).filter { it.holds(target) }.sortedBy { it.taken[target] ?: 0L }

    /** [me] writes (or deletes) [old] on page [page] of [rel], or inserts a row on [page]: whoever holds a predicate lock covering it now depends on [me]. */
    fun writeConflictIn(me: SXact, rel: Long, page: Int, item: Int, indexPages: List<Pair<Long, Int>> = emptyList()) {
        if (item > 0) synchronized(this) { me.locks.remove(Target.Tuple(rel, page, item)) }          // a tuple the transaction writes needs no read lock of its own
        if (me.doomed) fail("Canceled on identification as a pivot, during conflict in checking")
        val targets = ArrayList<Target>()
        if (item > 0) targets += Target.Tuple(rel, page, item)
        if (page >= 0) targets += Target.Page(rel, page)
        targets += Target.Relation(rel)
        for ((ir, ip) in indexPages) { targets += Target.Page(ir, ip); targets += Target.Relation(ir) }
        for (tg in targets) for (h in holders(tg)) if (h !== me && !h.doomed) flag(me, h, me, "write $tg")          // a doomed reader is going to abort anyway: it makes no new dependency
    }

    /** [me] read around what [other] changed (a version it cannot see was created or deleted by a concurrent serializable transaction): me -> other. */
    fun readConflictOut(me: SXact, xid: Long) {
        if (me.doomed) fail("Canceled on identification as a pivot, during conflict out checking")
        val other = byTop[xid] ?: retained.firstOrNull { it.topXid == xid } ?: return
        if (other !== me && !other.doomed) flag(me, me, other, "read")
    }

    /** Called when [me] commits: it may make an uncommitted pivot unable to commit, and cannot commit itself if it was chosen as a victim. */
    @Synchronized fun preCommit(me: SXact) {
        if (me.doomed) fail("Canceled on identification as a pivot, during commit attempt")
        for (t2 in me.inConf) if (!t2.committed && !t2.doomed)
            for (t1 in t2.inConf) if (t1 === me || (!t1.committed && !t1.readOnly && !t1.doomed)) { t2.doomed = true; break }
    }

    /** The running serializable read/write transactions other than [pid]'s: what a deferrable transaction must outwait. */
    @Synchronized fun activeReadWrite(pid: Int): List<SXact> = active.values.filter { it.pid != pid && !it.readOnly && !it.committed }.toList()
    fun isActive(x: SXact): Boolean = !x.committed && active[x.pid] === x
    /** Is a snapshot taken after [watched] all finished safe? Not if one of them committed with a read dependency on a transaction that committed before it. */
    @Synchronized fun safeAfter(watched: List<SXact>): Boolean = watched.none { w -> w.committed && w.outConf.any { it.committed && it.commitSeq < w.commitSeq } }

    @Synchronized fun committed(me: SXact) {
        me.committed = true; me.commitSeq = commitCounter.incrementAndGet()
        active.remove(me.pid); retained += me
        // committed transactions no running one overlaps with are forgotten
        val oldest = active.values.minOfOrNull { it.snapSeq } ?: Long.MAX_VALUE
        val gone = retained.filter { it.commitSeq <= oldest }
        for (g in gone) { retained.remove(g); byTop.remove(g.topXid); for (o in g.inConf) o.outConf.remove(g); for (o in g.outConf) o.inConf.remove(g); g.locks.clear(); g.inConf.clear(); g.outConf.clear() }
    }

    // ---- what a statement reads ---------------------------------------------------------------------------------------------------

    /** Takes the predicate locks for [stmt] as the transaction of [s] reads: only single-table reads follow the planner's path; anything else locks the relations it names. */
    fun readStatement(s: EngineSession, x: SXact, stmt: S) {
        // a transaction already chosen as a victim fails at its next read that takes predicate locks
        if (x.doomed) fail("Canceled on identification as a pivot, during conflict in checking")
        val tables = ArrayList<Triple<com.sunbeamforce.lethe.sql.QName, Expr?, Boolean>>()
        when (stmt) {
            is S.Select -> if (stmt.from.size == 1 && stmt.from[0] is com.sunbeamforce.lethe.sql.TableRef && stmt.setOp == null) tables += Triple((stmt.from[0] as com.sunbeamforce.lethe.sql.TableRef).name, stmt.where, true)
                           else AstWalk.visit(stmt) { n, _ -> if (n is com.sunbeamforce.lethe.sql.TableRef) tables += Triple(n.name, null, false) }
            is S.Update -> tables += Triple(stmt.table.name, stmt.where, stmt.from.isEmpty())
            is S.Delete -> tables += Triple(stmt.table.name, stmt.where, stmt.using.isEmpty())
            else -> {}
        }
        for ((name, where, planned) in tables) {
            val rel = runCatching { s.relationOf(name) }.getOrNull() as? Table ?: continue
            // a table with inheritance children is read through them too (a read that says ONLY is locked as the whole tree: a false conflict at worst)
            for (t in rel.inheritanceTree()) readTable(s, x, t, if (planned) where else null, stmt is S.Update || stmt is S.Delete)
        }
    }

    private fun readTable(s: EngineSession, x: SXact, t: Table, where: Expr?, writes: Boolean = false) {
        val oid = db.oidOf(t)
        val path = Planner(s).pathFor(t, where)
        conflictOut(s, x, t, if (path.kind == "seq") emptyList() else path.quals.ifEmpty { listOfNotNull(where) })          // a sequential scan examines every row, the others the ones the index returns
        if (path.kind == "seq") { lockRelation(x, oid); return }
        val rows = matching(s, t, path.quals.ifEmpty { listOfNotNull(where) })
        val idxName = path.index
        val idxOid = idxName?.let { n -> indexOid(s, t, n) }
        when (path.kind) {
            "index" -> { lockLeaves(s, x, t, idxName, rows, path.quals); if (!writes) for (v in rows) lockTuple(x, oid, v.page, v.item) }          // the rows an UPDATE or DELETE finds are written, which needs no read lock of its own
            "bitmap", "bitmapor", "bitmapand" -> { lockLeaves(s, x, t, idxName, rows, path.quals); if (!writes) for (v in rows) lockTuple(x, oid, v.page, v.item) }          // a bitmap heap scan locks each tuple it returns (a page with more than two of them is then locked as a whole)
        }
    }

    /** An index of [t] as the SSI sees it: its oid, key columns, and whether keys are unique. */
    class IdxInfo(val oid: Long, val cols: List<Int>, val unique: Boolean, val bulk: Boolean = false)

    fun indexesOf(t: Table): List<IdxInfo> =
        t.constraints.filter { it.keyExprs == null && it.where == null && it.columns.isNotEmpty() }.map { IdxInfo(db.oidOf(it), it.columns, true, it.name in t.bulkBuilt) } +
            t.plainIndexes.entries.map { IdxInfo(db.oidOf(it), it.value, false, it.key in t.bulkBuilt) } +
            t.exclusions.map { IdxInfo(db.oidOf(Pair(it, "index")), emptyList(), false) }

    /** The leaf page of [ix] a key belongs to: leaves hold keys in order, about 367 four-byte keys each (90% full); a repeated key shares its entry. Block 0 is the meta page. */
    fun leafPage(t: Table, ix: IdxInfo, key: List<Any?>, snap: com.sunbeamforce.lethe.engine.storage.Snapshot): Int {
        if (ix.cols.isEmpty()) return 1
        // the index holds an entry for every version that is not the same-page successor of a HOT update, dead ones included until a vacuum removes them
        val all = t.data.scan(); val hotSuccessors = all.filter { it.hotUpdated }.mapNotNull { it.next }.toSet()
        val rows = all.filter { it !in hotSuccessors }
        var w = 0; for (c in ix.cols) w += t.columns[c].type.let { if (it.typlen > 0) it.typlen else 12 }
        val entry = (com.sunbeamforce.lethe.engine.storage.HeapLayout.maxAlign(8 + w) + 4).toDouble()
        val usable = (com.sunbeamforce.lethe.engine.storage.HeapLayout.PAGE - com.sunbeamforce.lethe.engine.storage.HeapLayout.PAGE_HEADER - 16).toDouble()
        val keys = rows.map { r -> ix.cols.map { r.values[it] } }
        val dedup = ix.cols.none { c -> t.columns[c].type.let { ty -> ty is com.sunbeamforce.lethe.engine.types.NumericType || ty === com.sunbeamforce.lethe.engine.types.Float4 || ty === com.sunbeamforce.lethe.engine.types.Float8 } }
        fun bytesOf(ks: List<List<Any?>>): Double = if (ix.unique || !dedup) ks.size * entry else ks.groupingBy { it }.eachCount().values.sumOf { c -> if (c == 1) entry else (com.sunbeamforce.lethe.engine.storage.HeapLayout.maxAlign(8 + w + 6 * c) + 4).toDouble() }
        // dead versions the memory no longer holds still have index entries on the server: spread them over the keys in proportion
        val extra = if (ix.unique && !ix.bulk) maxOf(0, t.data.indexEntries - keys.size) else 0
        val total = bytesOf(keys) + extra * entry
        // an index grown by inserts keeps everything on its first leaf until that is full; each split leaves 90% (a whole number of entries) behind and the last leaf takes the rest.
        // A bulk build packs every leaf to 90% from the start.
        // a leaf that overflows at its right end (keys arriving in ascending order) leaves 90% behind; one that overflows in the middle (rows updated or inserted among older keys) splits in half
        val successors = all.mapNotNull { it.next }.toSet()
        val middle = ix.unique && (extra > 0 || rows.any { it in successors }) && all.count { it !in successors } * entry <= usable          // only when the rows that were inserted fit one leaf, so it was updates that overflowed it
        val frac = if (middle) 0.5 else 0.9
        val keep = if (ix.unique) Math.floor(usable * frac / entry) * entry else usable * 0.9
        val before = bytesOf(keys.filter { k -> compareKeys(k, key) < 0 }).let { b -> if (extra > 0 && keys.isNotEmpty()) b + extra * entry * (b / maxOf(1.0, bytesOf(keys))) else b }
        val leaf: Int = if (ix.bulk) 1 + Math.floor(before / keep).toInt()
            else if (total <= usable) 1
            else { val leaves = 1 + Math.ceil((total - usable) / keep).toInt(); minOf(1 + Math.floor(before / keep).toInt(), leaves) }
        lastLeaves = if (ix.bulk) 1 + Math.floor(total / keep).toInt() else if (total <= usable) 1 else 1 + Math.ceil((total - usable) / keep).toInt()
        return if (!ix.bulk && leaf > 2) leaf + 1 else leaf          // the root of an index grown by inserts is the third block once the first leaf has split, so later leaves are numbered one higher
    }

    private fun compareKeys(a: List<Any?>, b: List<Any?>): Int {
        for (i in a.indices) { val x = a[i]; val y = b[i]; if (x == null && y == null) continue; if (x == null) return 1; if (y == null) return -1; val c = TypeSupport.compare(x, y); if (c != 0) return c }
        return 0
    }

    /** An index scan locks the leaf pages from the one holding its first matching key to the one holding its last (or the page where a missing key would go). */
    private fun lockLeaves(s: EngineSession, x: SXact, t: Table, idxName: String?, rows: List<RowVersion>, quals: List<Expr>) {
        val ix = indexesOf(t).firstOrNull { i -> idxName != null && (t.constraints.firstOrNull { it.name == idxName }?.let { db.oidOf(it) } == i.oid || t.plainIndexes.entries.firstOrNull { it.key == idxName }?.let { db.oidOf(it) } == i.oid) } ?: return
        val snap = s.snapshot()
        val keys = rows.map { r -> ix.cols.map { r.values[it] } }.sortedWith { a, b -> compareKeys(a, b) }
        if (keys.isEmpty()) { lockPage(x, ix.oid, equalityLeaf(t, ix, quals, snap) ?: 1); return }
        val lo = leafPage(t, ix, keys.first(), snap); val hi = leafPage(t, ix, keys.last(), snap)
        for (p in lo..hi) lockPage(x, ix.oid, p)
    }

    private fun equalityLeaf(t: Table, ix: IdxInfo, quals: List<Expr>, snap: com.sunbeamforce.lethe.engine.storage.Snapshot): Int? {
        val key = ix.cols.map { c -> quals.firstNotNullOfOrNull { q -> (q as? Expr.Binary)?.takeIf { it.op == "=" && (it.left as? Expr.ColumnRef)?.name == t.columns[c].name }?.right as? Expr.Const }?.let { k -> runCatching { t.columns[c].type.parse(k.text ?: "") }.getOrNull() } ?: return null }
        return leafPage(t, ix, key, snap)
    }

    /** The index pages a row [values] being added to [t] goes into, one per index. */
    fun insertPages(t: Table, values: Array<Any?>, snap: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Pair<Long, Int>> =
        indexesOf(t).map { ix ->
            if (ix.cols.isEmpty()) return@map ix.oid to 1
            val page = leafPage(t, ix, ix.cols.map { values[it] }, snap)
            if (!ix.bulk && ix.unique) splitLocks(ix.oid, lastLeaves)
            ix.oid to page
        }

    private var lastLeaves = 1
    private val leavesSeen = HashMap<Long, Int>()
    private fun physical(leaf: Int) = if (leaf > 2) leaf + 1 else leaf

    /** When an index grows a leaf, the predicate locks on the pages it split are copied to the new page, so readers keep conflicting with writers on either half. */
    @Synchronized private fun splitLocks(ixOid: Long, leaves: Int) {
        val known = leavesSeen[ixOid] ?: (if (leaves > 2) leaves else 1)          // an index first seen with many leaves was not just split
        leavesSeen[ixOid] = leaves
        if (leaves <= known) return
        for (x in active.values + retained) {
            val held = (1..known).filter { x.holds(Target.Page(ixOid, physical(it))) }
            if (held.isNotEmpty()) for (q in known + 1..leaves) take(x, Target.Page(ixOid, physical(q)))
        }
    }

    private fun indexOid(s: EngineSession, t: Table, name: String): Long? =
        t.constraints.firstOrNull { it.name == name }?.let { db.oidOf(it) } ?: t.plainIndexes.entries.firstOrNull { it.key == name }?.let { db.oidOf(it) }

    /** The versions the scan reads whose creator or deleter is a concurrent transaction: the reader did not see that change, so it depends on that transaction. */
    private fun conflictOut(s: EngineSession, x: SXact, t: Table, quals: List<Expr>) {
        val a = Analyzer(s.session); val scope = Queries.scopeOf(t, null)
        val bound = quals.mapNotNull { q -> runCatching { a.boolean(a.bind(q, scope)) }.getOrNull() }
        val ctx = EvalContext(s.ssiParams, s); val snap = s.snapshot(); val mgr = db.transactions
        for (v in t.data.scan()) {
            if (bound.any { b -> b.eval(v.values, ctx) != true }) continue
            val xmin = v.xmin; val xmax = v.xmax
            if (System.getProperty("lethe.ssi.debug") != null) System.err.println("SSI examine pid=${x.pid} xmin=$xmin xmax=$xmax sees(xmin)=${snap.sees(xmin)} sees(xmax)=${xmax != 0L && snap.sees(xmax)}")
            if (!snap.sees(xmin)) { if (!s.isOwn(xmin) && mgr.statusOf(xmin) != com.sunbeamforce.lethe.engine.storage.TransactionManager.Status.ABORTED) readConflictOut(x, mgr.top(xmin)) }
            else if (xmax != 0L && !snap.sees(xmax) && !s.isOwn(xmax) && mgr.statusOf(xmax) != com.sunbeamforce.lethe.engine.storage.TransactionManager.Status.ABORTED) readConflictOut(x, mgr.top(xmax))
        }
    }

    /** The visible rows of [t] that satisfy every condition in [quals]. */
    private fun matching(s: EngineSession, t: Table, quals: List<Expr>): List<RowVersion> {
        val a = Analyzer(s.session); val scope = Queries.scopeOf(t, null)
        val bound = quals.mapNotNull { q -> runCatching { a.boolean(a.bind(q, scope)) }.getOrNull() }
        val ctx = EvalContext(s.ssiParams, s); val snap = s.snapshot()
        return t.data.scan().filter { it.visibleTo(snap) && bound.all { b -> b.eval(it.values, ctx) == true } }
    }
}
