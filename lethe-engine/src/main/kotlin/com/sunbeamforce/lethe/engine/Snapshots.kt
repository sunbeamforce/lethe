// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.storage.TransactionManager

/**
 * The committed rows of every table and the position of every sequence at one moment. [Database.restore] puts a database back to it without replacing the
 * database object, so open connections (a pool) stay valid: this is how a test starts from the migrated state again.
 */
internal class DataSnapshot internal constructor(
    internal val tables: List<TableState>,
    internal val sequences: List<Triple<String, Sequence, Pair<Long?, Long?>>>,
    /** [Database.totalWrites] when the snapshot was taken. */
    internal val writesAtSnapshot: Long,
    internal val largeObjects: Map<Long, Pair<String, ByteArray>> = emptyMap(),
) {
    internal class TableState(val table: Table, val columns: List<Column>, val rows: List<Array<Any?>>)
}

internal fun Database.snapshot(): DataSnapshot {
    val snap = transactions.snapshot(emptyList())
    val states = allTables().map { t -> DataSnapshot.TableState(t, t.columns, t.data.scan().filter { it.visibleTo(snap) }.map { it.values }) }
    return DataSnapshot(states, allSequences().map { (schema, s) -> Triple(schema, s, s.position()) }, totalWrites.get(), largeObjects.copyAll())
}

/** Has anything been written since [snapshot] was taken? */
internal fun Database.changedSince(snapshot: DataSnapshot): Boolean = totalWrites.get() != snapshot.writesAtSnapshot

/**
 * Puts the data back to [snapshot]. Tables and sequences created since are dropped, dropped ones come back; a table whose columns changed since cannot be restored
 * (the snapshot's rows no longer fit) and makes this fail before anything is touched. Nothing may be running: a transaction in progress is refused.
 */
internal fun Database.restore(snapshot: DataSnapshot) {
    check(!transactions.hasActive()) { "cannot restore a database snapshot while a transaction is running" }
    for (s in snapshot.tables) check(s.table.columns === s.columns) { "table ${s.table.name} was altered since the snapshot; take a new snapshot after changing the schema" }
    val keep = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Table, Boolean>()).also { set -> snapshot.tables.forEach { set += it.table } }
    for (t in allTables()) if (t !in keep) dropTable(t)
    val keepSeq = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Sequence, Boolean>()).also { set -> snapshot.sequences.forEach { set += it.second } }
    for ((schema, s) in allSequences()) if (s !in keepSeq) dropSequence(schema, s.name)
    for (s in snapshot.tables) if (table(s.table.schema, s.table.name) !== s.table) addTable(s.table)
    for ((schema, s, _) in snapshot.sequences) if (sequence(schema, s.name) !== s) addSequence(schema, s)
    largeObjects.replaceAll(snapshot.largeObjects)
    val session = Engine(this).connect()
    try {
        val ctx = EvalContext(emptyArray(), session)
        for (s in snapshot.tables) {
            val t = s.table
            val versions = s.rows.map { RowVersion(TransactionManager.FROZEN, it) }
            t.data.replaceAll(versions)
            for (c in t.constraints) c.index.clear()
            for (v in versions) for (c in t.constraints) { val key = session.dml.uniqueKey(t, c, v.values, ctx) ?: continue; c.index.computeIfAbsent(key) { ArrayList() }.add(v) }
            for (name in t.plainIndexes.keys.toList()) t.rebuildPlainIndex(name)
        }
    } finally { session.close() }
    for ((_, s, position) in snapshot.sequences) s.moveTo(position)
    schemaGeneration.incrementAndGet()          // cached plans look the tables up again
}
