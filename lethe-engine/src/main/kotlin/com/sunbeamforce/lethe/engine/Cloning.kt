// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.storage.TransactionManager
import com.sunbeamforce.lethe.engine.types.TypeSupport

/** Creates databases as copies of a template (`CREATE DATABASE ... TEMPLATE`): the schema, sequence positions and the committed rows. Rows are frozen (visible to everyone) in the copy. */
internal object Cloning {
    /** The foreign-data wrappers, servers and user mappings of [template], as new objects of [copy] (servers point at the copied wrappers). */
    private fun cloneForeignData(template: Database, copy: Database): java.util.IdentityHashMap<ForeignServer, ForeignServer> {
        val wrappers = java.util.IdentityHashMap<ForeignDataWrapper, ForeignDataWrapper>()
        for (wrapper in template.foreign.wrappers()) {
            val clone = ForeignDataWrapper(wrapper.name, wrapper.owner, wrapper.options)
            clone.acl = wrapper.acl
            wrappers[wrapper] = clone
            copy.foreign.add(clone)
        }
        val servers = java.util.IdentityHashMap<ForeignServer, ForeignServer>()
        for (server in template.foreign.servers()) {
            val clone = ForeignServer(server.name, wrappers.getValue(server.wrapper), server.type, server.version, server.options, server.owner)
            clone.acl = server.acl
            servers[server] = clone
            copy.foreign.add(clone)
        }
        for (mapping in template.foreign.mappings()) {
            copy.foreign.add(UserMapping(servers.getValue(mapping.server), mapping.user, mapping.options))
        }
        return servers
    }

    /** A new database with the committed contents of [template]. Row value arrays are shared (they are never modified in place); only the version records and indexes are new. */
    internal fun clone(template: Database, name: String): Database {
        val copy = Database(name)
        val snap = template.transactions.snapshot(emptyList())
        val tableMap = java.util.IdentityHashMap<Table, Table>()
        val seqMap = java.util.IdentityHashMap<Sequence, Sequence>()
        for ((schema, seq) in template.allSequences().filter { !isTempSchema(it.first) }) { val c = seq.copyOf(); c.owner = seq.owner; seqMap[seq] = c; copy.addSchemaIfMissing(schema); copy.addSequence(schema, c); c.acl = seq.acl }
        for (schema in template.schemaNames().filter { !isTempSchema(it) }) { copy.addSchemaIfMissing(schema); copy.schemaOwners[schema] = template.schemaOwner(schema) }
        // enum types are copied (a later ALTER TYPE in the copy must not touch the template), and the cloned columns point at the copies
        val enumMap = java.util.IdentityHashMap<com.sunbeamforce.lethe.engine.types.EnumType, com.sunbeamforce.lethe.engine.types.EnumType>()
        for (e in template.allEnums()) { val c = com.sunbeamforce.lethe.engine.types.EnumType(e.oid, e.arrayOid, e.schema, e.name, e.labels); c.owner = e.owner; enumMap[e] = c; copy.addEnum(c); c.acl = e.acl }
        fun mapType(t: com.sunbeamforce.lethe.engine.types.PgType): com.sunbeamforce.lethe.engine.types.PgType = when (t) { is com.sunbeamforce.lethe.engine.types.EnumType -> enumMap[t] ?: t; is com.sunbeamforce.lethe.engine.types.ArrayType -> com.sunbeamforce.lethe.engine.types.ArrayType(mapType(t.element)); else -> t }
        fun mapColumns(cols: List<Column>) = cols.map { c -> val m = mapType(c.type); if (m === c.type) c else Column(c.name, m, c.notNull, c.default, c.identity, c.generated) }
        val servers = cloneForeignData(template, copy)
        for (t in template.allTables().filter { !isTempSchema(it.schema) }) {
            val n = Table(t.schema, t.name, mapColumns(t.columns), t.constraints.map { UniqueConstraint(it.name, it.columns, it.primary, it.isIndex, it.keyExprs, it.where, it.deferrable, it.initiallyDeferred) }.toMutableList())
            n.owner = t.owner
            n.ownedSequences += t.ownedSequences.map { seqMap[it] ?: it }
            n.checks += t.checks.map { CheckConstraint(it.name, it.expr, it.inhCount, it.local) }
            n.plainIndexes.putAll(t.plainIndexes)
            n.plainDefs.putAll(t.plainDefs)
            n.columnInhCount.putAll(t.columnInhCount)
            n.columnInheritedOnly.addAll(t.columnInheritedOnly)
            n.columnLocalNotNull.addAll(t.columnLocalNotNull)
            n.dropped += t.dropped
            n.replicaIdentity = t.replicaIdentity
            n.replicaIndex = t.replicaIndex
            n.foreignServer = t.foreignServer?.let { servers.getValue(it) }
            n.foreignOptions = t.foreignOptions
            n.columnForeignOptions.putAll(t.columnForeignOptions)
            n.unlogged = t.unlogged
            tableMap[t] = n; n.notNullNames.putAll(t.notNullNames); copy.addTable(n); n.acl = t.acl; n.columnAcls.putAll(t.columnAcls)
        }
        for (t in template.allTables().filter { !isTempSchema(it.schema) }) {          // partition structure: keys, partitions with their bounds, parents
            val n = tableMap[t]!!
            t.partitionKey?.let { n.partitionKey = it }
            for (p in t.partitions) { val c = tableMap[p.table]!!; n.partitions += Partition(c, p.bound); c.partitionParent = n; c.partitionBound = p.bound }
            n.inheritParents += t.inheritParents.map { tableMap.getValue(it) }
            n.inheritChildren += t.inheritChildren.map { tableMap.getValue(it) }
        }
        for (p in template.publications.all()) {
            val clone = Publication(p.name, p.owner, p.allTables)
            clone.insert = p.insert; clone.update = p.update; clone.delete = p.delete
            clone.truncate = p.truncate; clone.viaRoot = p.viaRoot; clone.storedGenerated = p.storedGenerated
            clone.tables += p.tables.mapNotNull { tableMap[it] }
            for ((table, spec) in p.specs) tableMap[table]?.let { clone.specs[it] = spec }
            clone.schemas += p.schemas
            copy.publications.add(clone)
        }
        for (t in template.allTables().filter { !isTempSchema(it.schema) }) for (fk in t.foreignKeys) tableMap[t]!!.foreignKeys += ForeignKey(fk.name, tableMap[t]!!, fk.columns, tableMap[fk.refTable]!!, fk.refColumns, fk.onDelete, fk.onUpdate, fk.deferrable, fk.initiallyDeferred)
        // views, dependencies first; what each reads is looked up again in the copy
        val viewMap = java.util.IdentityHashMap<View, View>()
        for (t in template.allTables().filter { !isTempSchema(it.schema) }) {          // row level security: the flags and the policies, with the tables they read mapped to the clone's
            val n = tableMap[t]!!
            n.rowSecurity = t.rowSecurity; n.forceRowSecurity = t.forceRowSecurity
            n.policies += t.policies.map { Policy(it.name, it.command, it.permissive, it.roles, it.using, it.check, it.usingText, it.checkText, it.relations.map { r -> (r as? Table)?.let { x -> tableMap[x] } ?: r }.toSet(), it.calls, it.columns) }
        }
        copy.roles += template.roles; copy.roleAttrs.putAll(template.roleAttrs); copy.memberships.addAll(template.memberships); copy.defaultAcls.addAll(template.defaultAcls); copy.schemaAcls.putAll(template.schemaAcls); copy.databaseAcls.putAll(template.databaseAcls)          // roles belong to the cluster, so a clone keeps them
        val pending = ArrayList(template.allViews().filter { !isTempSchema(it.schema) })
        while (pending.isNotEmpty()) {
            val ready = pending.filter { v -> v.dependsOn.all { d -> d !is View || viewMap.containsKey(d) } }.ifEmpty { pending.toList() }
            for (v in ready) {
                val deps = v.dependsOn.mapNotNull { d -> when (d) { is Table -> tableMap[d]; is View -> viewMap[d]; else -> d } }.toSet<Relation>()
                val nv = View(v.schema, v.name, mapColumns(v.columns), v.query, deps); nv.owner = v.owner; nv.columnAcls.putAll(v.columnAcls); nv.bindings = v.bindings.mapValues { (_, r) -> when (r) { is Table -> tableMap[r] ?: r; is View -> viewMap[r] ?: r; else -> r } }; viewMap[v] = nv; copy.addView(nv); nv.acl = v.acl; pending.remove(v)
            }
        }
        // rows and indexes, through a session on the new database so key expressions evaluate with the normal machinery
        val session = Engine(copy).connect()
        val ctx = EvalContext(emptyArray(), session)
        for (t in template.allTables().filter { !isTempSchema(it.schema) }) {
            val n = tableMap[t]!!
            for (v in t.data.scan()) {
                if (!v.visibleTo(snap)) continue
                val nv = RowVersion(TransactionManager.FROZEN, v.values)
                n.data.append(nv)
                for (c in n.constraints) { val key = session.dml.uniqueKey(n, c, nv.values, ctx) ?: continue; c.index.computeIfAbsent(key) { ArrayList() }.add(nv) }
            }
            for (name in n.plainIndexes.keys.toList()) n.rebuildPlainIndex(name)
        }
        return copy
    }
}
