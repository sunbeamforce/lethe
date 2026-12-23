// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.storage.TableData
import com.sunbeamforce.lethe.engine.storage.TransactionManager
import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.Statement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A dropped column: only the number it held and the shape of its type stay (`pg_attribute` shows them as `........pg.dropped.N........`). */
internal class DroppedColumn(
    val attnum: Int,
    val type: PgType,
    val collation: String?,
    /** How many parents the column came from, and whether the table also declared it itself. */
    val inhCount: Int = 0,
    val local: Boolean = true,
)

internal class Column(val name: String, val type: PgType, val notNull: Boolean, val default: Expr?, val identity: com.sunbeamforce.lethe.sql.Statement.IdentityKind? = null, val generated: Expr? = null,
             /** The domain this column was declared with ([type] is its base type). */ val domain: com.sunbeamforce.lethe.engine.types.DomainType? = null,
             /** The collation written for the column (`default` when none); text is ordered bytewise whatever it is. */ val collation: String? = null) {
    /** The default a new row gets: the column's own, else the domain's *as it is now* (the server looks it up when the row is made, so ALTER DOMAIN ... DROP DEFAULT reaches existing tables). */
    val effectiveDefault: Expr? get() = default ?: domain?.default
    fun copy(name: String = this.name, notNull: Boolean = this.notNull, default: Expr? = this.default, identity: com.sunbeamforce.lethe.sql.Statement.IdentityKind? = this.identity, generated: Expr? = this.generated, collation: String? = this.collation) = Column(name, type, notNull, default, identity, generated, domain, collation)
}

/** A UNIQUE or PRIMARY KEY constraint, enforced by a hash index over the visible versions. */
internal class UniqueConstraint(var name: String, var columns: List<Int>, val primary: Boolean, val isIndex: Boolean = false, var keyExprs: List<Expr>? = null, var where: Expr? = null, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false) {
    private var boundFor: List<Column>? = null
    private var boundKeys: List<Bound> = emptyList(); private var boundWhere: Bound? = null

    /** The key expressions and predicate bound against [t]'s current columns (rebound after ALTER TABLE). */
    internal fun bound(t: Table, session: com.sunbeamforce.lethe.engine.types.Session): Pair<List<Bound>, Bound?> {
        if (boundFor !== t.columns) {
            val a = Analyzer(session); val scope = Queries.scopeOf(t, null)
            boundKeys = keyExprs!!.map { a.defaultType(a.bind(it, scope)) }
            boundWhere = where?.let { a.boolean(a.bind(it, scope)) }
            boundFor = t.columns
        }
        return boundKeys to boundWhere
    }
    internal val index = ConcurrentHashMap<List<Any?>, MutableList<RowVersion>>()
}

/** A sequence with Postgres's options. `nextval` is not transactional: a rolled-back transaction does not give its numbers back. */
internal class Sequence(var name: String, options: com.sunbeamforce.lethe.sql.Statement.SequenceOptions = com.sunbeamforce.lethe.sql.Statement.SequenceOptions()) : AclHolder {
    /** The role that owns it (empty until the catalog records the creating role), and its access list (null: the default one). */
    @Volatile override var owner: String = ""
    @Volatile override var acl: List<AclEntry>? = null
    /** `smallint`, `integer` or `bigint`: the range the sequence may use (serial and identity columns take their column's type). */
    var dataType: String = options.dataType ?: "bigint"; private set
    private val typeMax: Long get() = when (dataType) { "smallint" -> 32767L; "integer" -> 2147483647L; else -> Long.MAX_VALUE }
    private val typeMin: Long get() = when (dataType) { "smallint" -> -32768L; "integer" -> -2147483648L; else -> Long.MIN_VALUE }
    var cache: Long = options.cache ?: 1; private set
    var increment: Long = options.increment ?: 1; private set
    var min: Long = options.min ?: if (increment > 0) 1 else typeMin; private set
    var max: Long = options.max ?: if (increment > 0) typeMax else -1; private set
    var start: Long = options.start ?: if (increment > 0) min else max; private set
    var cycle: Boolean = options.cycle; private set
    internal var current: Long? = null
    /** As [Table.createdBy]. */
    @Volatile var createdBy = 0L
    @Volatile var lastValue: Long? = null

    init { validate() }

    private fun validate() {
        if (increment == 0L) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "INCREMENT must not be zero")
        if (cache < 1) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "CACHE ($cache) must be greater than zero")
        if (max > typeMax) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "MAXVALUE ($max) is out of range for sequence data type $dataType")
        if (min < typeMin) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "MINVALUE ($min) is out of range for sequence data type $dataType")
        if (min > max) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "MINVALUE ($min) must be less than MAXVALUE ($max)")
        if (start < min) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "START value ($start) cannot be less than MINVALUE ($min)")
        if (start > max) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "START value ($start) cannot be greater than MAXVALUE ($max)")
    }

    /** `ALTER SEQUENCE ... INCREMENT/MINVALUE/MAXVALUE/START/CYCLE`: only what the statement wrote changes. Returns what was there before, to undo it. */
    @Synchronized fun alter(o: com.sunbeamforce.lethe.sql.Statement.SequenceOptions): com.sunbeamforce.lethe.sql.Statement.SequenceOptions {
        val before = com.sunbeamforce.lethe.sql.Statement.SequenceOptions(start, increment, min, max, cycle, cycleGiven = true, cache = cache, dataType = dataType)
        val (i, mn, mx, st, cy) = listOf(increment, min, max, start, cycle)
        val oldCache = cache; val oldType = dataType
        try {
            o.dataType?.let { nt -> val wasMax = max == typeMax; val wasMin = min == typeMin; dataType = nt; if (wasMax && o.max == null && increment > 0) max = typeMax; if (wasMin && o.min == null && increment < 0) min = typeMin }
            o.cache?.let { cache = it }
            o.increment?.let { increment = it }; o.min?.let { min = it }; o.max?.let { max = it }; o.start?.let { start = it }; if (o.cycleGiven) cycle = o.cycle
            validate()
            restartAt?.let { r -> if (r < min || r > max) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "RESTART value ($r) cannot be ${if (r < min) "less than MINVALUE ($min)" else "greater than MAXVALUE ($max)"}") }
        } catch (e: PgException) { increment = i as Long; min = mn as Long; max = mx as Long; start = st as Long; cycle = cy as Boolean; cache = oldCache; dataType = oldType; throw e }
        return before
    }
    @Synchronized fun restore(o: com.sunbeamforce.lethe.sql.Statement.SequenceOptions) { increment = o.increment!!; min = o.min!!; max = o.max!!; start = o.start!!; cycle = o.cycle; o.cache?.let { cache = it }; o.dataType?.let { dataType = it } }

    @Synchronized fun next(): Long {
        val c = current
        val n = if (c == null) (restartAt ?: start) else {
            val sum = c.toBigInteger() + increment.toBigInteger()
            if (sum > max.toBigInteger() || sum < min.toBigInteger()) {
                if (!cycle) throw PgException("2200H", "nextval: reached ${if (increment > 0) "maximum" else "minimum"} value of sequence \"$name\" (${if (increment > 0) max else min})")
                if (increment > 0) min else max
            } else sum.toLong()
        }
        current = n; lastValue = n
        if (blockLeft == 0L) {                                       // a new block of `cache` values is set aside; pg_sequences shows its last value
            val room = if (increment > 0) (max.toBigInteger() - n.toBigInteger()) / increment.toBigInteger() else (n.toBigInteger() - min.toBigInteger()) / (-increment).toBigInteger()
            val steps = minOf((cache - 1).toBigInteger(), room).toLong()
            reservedEnd = n + steps * increment; blockLeft = steps + 1
        }
        blockLeft--
        return n
    }
    private var blockLeft = 0L
    /** The `last_value` of `pg_sequences`: the end of the block set aside by the latest call (null before the first call). */
    @get:Synchronized var reservedEnd: Long? = null; private set

    @Synchronized fun set(v: Long, isCalled: Boolean = true) {
        if (v < min || v > max) throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "setval: value $v is out of bounds for sequence \"$name\" ($min..$max)")
        if (isCalled) { current = v; lastValue = v; reservedEnd = v; blockLeft = 0 }
        else { current = null; restartAt = v; reservedEnd = null; blockLeft = 0 }          // not called yet: the next nextval returns v
    }

    /** `RESTART`: the next call returns the start value again. */
    /** A new sequence with the same options and position (used when a database is cloned). */
    @Synchronized fun copyOf(): Sequence = Sequence(name, com.sunbeamforce.lethe.sql.Statement.SequenceOptions(start, increment, min, max, cycle, cache = cache, dataType = dataType)).also { it.current = current; it.lastValue = lastValue; it.reservedEnd = reservedEnd; it.blockLeft = blockLeft; it.restartAt = restartAt }

    /** The position, for [DataSnapshot]. */
    @Synchronized internal fun position(): Pair<Long?, Long?> = current to lastValue
    @Synchronized internal fun moveTo(position: Pair<Long?, Long?>) { current = position.first; lastValue = position.second; restartAt = null; reservedEnd = position.second; blockLeft = 0 }

    @Synchronized fun restart(with: Long? = null) {
        if (with != null && (with < min || with > max)) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "RESTART value ($with) cannot be ${if (with < min) "less than MINVALUE ($min)" else "greater than MAXVALUE ($max)"}")
        current = null; restartAt = with; reservedEnd = null; blockLeft = 0
    }
    internal var restartAt: Long? = null
}

internal enum class FkAction { NO_ACTION, RESTRICT, CASCADE, SET_NULL, SET_DEFAULT }

/** A foreign key from [table] columns [columns] to [refTable] columns [refColumns] (immediate checking). */
internal class ForeignKey(var name: String, val table: Table, var columns: List<Int>, val refTable: Table, var refColumns: List<Int>, val onDelete: FkAction, val onUpdate: FkAction, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false)

/** [inhCount]: how many parents define the constraint too (`coninhcount`); [local]: it was also written on this table (`conislocal`). */
internal class CheckConstraint(var name: String, var expr: Expr, var inhCount: Int = 0, var local: Boolean = true)

/** One `column-or-expression WITH operator` of an exclusion constraint; [display] is how the server prints it in messages. */
internal class ExclusionElement(val expr: Expr, val op: String, val display: String)

/**
 * `EXCLUDE USING method (...)`: no two rows may have every element pair satisfy its operator. Rows are bucketed by the elements whose operator is `=`;
 * only rows of one bucket are tested against each other with the remaining operators.
 */
internal class ExclusionConstraint(var name: String, val method: String, var elements: List<ExclusionElement>, var where: Expr?, val deferrable: Boolean, val initiallyDeferred: Boolean) {
    internal val index = ConcurrentHashMap<List<Any?>, MutableList<RowVersion>>()
    private var boundFor: List<Column>? = null
    internal class BoundExclusion(val keys: List<Bound>, val eqSlots: List<Int>, val conds: List<Bound>, val whereNew: Bound?)
    private var bound: BoundExclusion? = null

    /** The elements bound against the new row (slots 0 until n) and, for the pairwise tests, against an existing row (slots n until 2n). */
    internal fun bound(t: Table, session: com.sunbeamforce.lethe.engine.types.Session): BoundExclusion {
        if (boundFor !== t.columns || bound == null) {
            val n = t.columns.size
            val a = Analyzer(session)
            val newScope = Scope(t.columns.mapIndexed { i, c -> ScopeColumn(t.name, c.name, c.type, i) })
            val oldScope = Scope(t.columns.mapIndexed { i, c -> ScopeColumn(t.name, c.name, c.type, n + i) })
            val keys = elements.map { a.defaultType(a.bind(it.expr, newScope)) }
            val olds = elements.map { a.defaultType(a.bind(it.expr, oldScope)) }
            val conds = elements.indices.map { i -> a.binaryOp(elements[i].op, keys[i], olds[i]) }
            bound = BoundExclusion(keys, elements.indices.filter { elements[it].op == "=" }, conds, where?.let { a.boolean(a.bind(it, newScope)) })
            boundFor = t.columns
        }
        return bound!!
    }
}

/** Anything a FROM clause can read: a stored table or a virtual catalog relation. */
internal interface Relation {
    val schema: String
    val name: String
    val columns: List<Column>
    fun rows(session: EngineSession, snapshot: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Array<Any?>>
}

/**
 * A view: a stored query, run (and planned against the catalog as it is then) every time the view is read. [dependsOn] are the relations the query reads, so DROP
 * can refuse or cascade; [createdBy] is as for [Table.createdBy].
 */
internal class View(override var schema: String, override var name: String, override var columns: List<Column>, val query: com.sunbeamforce.lethe.sql.Statement.Select, var dependsOn: Set<Relation>, val checkOption: String? = null) : Relation, AclHolder {
    /** The role that owns it (empty until the catalog records the creating role), and its access list (null: the default one). */
    @Volatile override var owner: String = ""
    @Volatile override var acl: List<AclEntry>? = null
    @Volatile var createdBy = 0L
    /** The relation each table name in [query] meant when the view was created, so the view keeps reading the same table after the table is renamed or moved to another schema. */
    val columnAcls = ConcurrentHashMap<String, List<AclEntry>>()
    /** `WITH (security_invoker = true)`: the view reads its tables with the caller's rights, not its owner's. */
    @Volatile var securityInvoker = false
    var bindings: Map<Pair<String?, String>, Relation> = emptyMap()
    /** For a table that had a column renamed after the view was created: the table's current column name to the name the view's query uses. */
    val columnAliases = HashMap<Relation, Map<String, String>>()
    /** INSTEAD OF triggers: what INSERT, UPDATE and DELETE on the view run instead. */
    val triggers = java.util.concurrent.CopyOnWriteArrayList<TriggerDef>()
    override fun rows(session: EngineSession, snapshot: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Array<Any?>> = session.viewRows(this, snapshot)
}

/** A catalog relation (`pg_catalog.pg_settings`, ...) whose rows are computed from engine state on every scan. */
internal class VirtualRelation(
    override val schema: String, override val name: String, private val base: List<Column>,
    /** How PostgreSQL 18 and later differ: the columns, and each row to match them (null when the relation is the same); see [from18]. */
    private var since18: Pair<(List<Column>) -> List<Column>, (List<Any?>) -> List<Any?>>? = null,
    private val source: (EngineSession) -> List<Array<Any?>>,
) : Relation {
    /** Declares how PostgreSQL 18 and later change this relation: [columns] edits the column list and [row] each row, to match. */
    fun from18(columns: (List<Column>) -> List<Column>, row: (List<Any?>) -> List<Any?>): VirtualRelation { since18 = columns to row; return this }
    /** The columns before PostgreSQL 18's changes (row adapters index into the rows the source produces, which have these). */
    val baseColumns: List<Column> get() = base
    private val adapted: List<Column> by lazy { since18?.first?.invoke(base) ?: base }
    override val columns: List<Column> get() = if (since18 != null && PostgresVersion.default.major >= 18) adapted else base
    override fun rows(session: EngineSession, snapshot: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Array<Any?>> {
        val out = source(session)
        val change = since18
        return if (change != null && PostgresVersion.default.major >= 18) out.map { change.second(it.asList()).toTypedArray() } else out
    }
}

internal class Table(override var schema: String, name: String, columns: List<Column>, val constraints: MutableList<UniqueConstraint>) : Relation, AclHolder {
    /** Held while a row version claims its unique keys: the check for a conflicting key and the entry of the new version into the key lists are one step (two sessions must not both see "no conflict"). */
    internal val uniqueLock = Any()
    val exclusions = java.util.concurrent.CopyOnWriteArrayList<ExclusionConstraint>()
    /** PostgreSQL 18 and later: the name of the constraint behind each NOT NULL column (`t_col_not_null`), by column name; empty in earlier profiles. */
    val notNullNames = LinkedHashMap<String, String>()
    override var name: String = name
    override var columns: List<Column> = columns
    /** Privileges granted on single columns (`GRANT SELECT (a) ON t`), by column name. */
    val columnAcls = ConcurrentHashMap<String, List<AclEntry>>()
    /** The index `CLUSTER` uses when none is named (`ALTER TABLE ... CLUSTER ON`). */
    @Volatile var clusteredOn: String? = null
    /** The role that owns it (empty until the catalog records the creating role), and its access list (null: the default one). */
    @Volatile override var owner: String = ""
    @Volatile override var acl: List<AclEntry>? = null
    /** `pg_class.relpages` and `reltuples` as the last `ANALYZE` or `VACUUM` left them (-1 tuples: never). */
    /** Indexes built over rows that already existed (a sorted bulk build, about 90% full) rather than grown by inserts. */
    val bulkBuilt: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** What the last index build or ANALYZE left in `pg_class` for each index: pages and rows (an index is not re-counted when rows are added). */
    val indexRel: MutableMap<String, Pair<Int, Float>> = java.util.concurrent.ConcurrentHashMap()
    fun indexNames(): List<String> = constraints.map { it.name } + plainIndexes.keys + exclusions.map { it.name }
    @Volatile var relPages = 0
    @Volatile var relTuples = -1f
    /** What the last `ANALYZE` found out about each column (`pg_stats`); empty until the table is analysed. */
    @Volatile var stats: Map<String, ColumnStats> = emptyMap()
    val data = TableData().also { d -> if (System.getProperty("lethe.layout") != "off") {
        var fixedFor: List<Column>? = null; var fixedSize = -1
        d.sizer = { vals ->
            val cols = columns
            if (fixedFor !== cols) { fixedFor = cols; fixedSize = if (cols.all { it.type.typlen > 0 }) TupleSizer.size(cols, Array(cols.size) { 0 }) else -1 }
            // a row of fixed-width columns with no nulls always has the same size
            if (fixedSize >= 0 && vals.none { it == null }) fixedSize else TupleSizer.size(cols, vals)
        }
        var cachedSig = -1; var cachedCols = IntArray(0)
        d.indexedChanged = { old, new ->
            val sig = constraints.size * 1009 + plainIndexes.size * 31 + exclusions.size + System.identityHashCode(columns) * 7
            if (sig != cachedSig) {
                val cols = HashSet<Int>(); constraints.forEach { cols += it.columns }; plainIndexes.values.forEach { cols += it }
                exclusions.forEach { ex -> ex.elements.forEach { e -> (e.expr as? com.sunbeamforce.lethe.sql.Expr.ColumnRef)?.let { c -> cols += columnIndex(c.name) } } }
                cachedCols = cols.toIntArray(); cachedSig = sig
            }
            var changed = false
            for (c in cachedCols) if (c in old.indices && c in new.indices && old[c] != new[c]) { changed = true; break }
            changed
        }
    } }
    /** `CREATE UNLOGGED TABLE`: stored like any table here, but the catalog says so (`relpersistence` is `u`). */
    @Volatile var unlogged = false
    /** ON COMMIT of a temporary table: PRESERVE, DELETE or DROP; null when it was not written. */
    @Volatile var onCommit: String? = null
    /** While CREATE TABLE builds this table: the constraint names written in the statement, which names made up for the others must avoid. */
    @Volatile var reservedNames: Set<String> = emptySet()
    /** ROW LEVEL SECURITY: enabled, and forced on the table's owner as well. Policies are stored; nothing is filtered here (every session is a superuser). */
    @Volatile var rowSecurity = false
    @Volatile var forceRowSecurity = false
    val policies = java.util.concurrent.CopyOnWriteArrayList<Policy>()
    /** The transaction (top-level id) that created this table while it is not known to have committed: other sessions do not see the table until it has. 0 once committed. */
    @Volatile var createdBy = 0L
    val ownedSequences = ArrayList<Sequence>()
    /** Triggers defined on this table. */
    val triggers = java.util.concurrent.CopyOnWriteArrayList<TriggerDef>()
    /** A partitioned table's key and direct partitions; it holds no rows itself. A partition knows its parent and the bound it was attached with. */
    @Volatile var partitionKey: PartitionKey? = null
    val partitions = java.util.concurrent.CopyOnWriteArrayList<Partition>()
    @Volatile var partitionParent: Table? = null
    @Volatile var partitionBound: PartitionBound? = null
    /** The tables that actually store rows: this table, or the leaves below it when it is partitioned. */
    fun leaves(): List<Table> = if (partitionKey == null) listOf(this) else partitions.flatMap { it.table.leaves() }
    /** Table inheritance (not partitioning): the tables this one inherits from, in the order of INHERITS, and the tables that inherit from it. */
    val inheritParents = java.util.concurrent.CopyOnWriteArrayList<Table>()
    val inheritChildren = java.util.concurrent.CopyOnWriteArrayList<Table>()
    /** For a column that has parents: how many define it (`attinhcount`); a column not in the map is this table's own. */
    val columnInhCount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Columns that were not also written on this table (`attislocal` is false for them). */
    val columnInheritedOnly = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Columns whose NOT NULL was also written on this table although a parent has it (PostgreSQL 18 keeps the constraint local then). */
    val columnLocalNotNull = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** A foreign table: its server and the options of the table and of each column. [foreignServer] is null for an ordinary table. */
    /** REPLICA IDENTITY: d default, f full, n nothing, i index (named by [replicaIndex], which stays null if that index was dropped). */
    @Volatile var replicaIdentity: Char = 'd'
    @Volatile var replicaIndex: String? = null
    @Volatile var foreignServer: ForeignServer? = null
    @Volatile var foreignOptions: List<Pair<String, String>> = emptyList()
    val columnForeignOptions = java.util.concurrent.ConcurrentHashMap<String, List<Pair<String, String>>>()
    /** This table and every table below it, each once, parents before children. */
    fun inheritanceTree(): List<Table> {
        val tree = LinkedHashSet<Table>()
        fun walk(table: Table) {
            if (tree.add(table)) table.inheritChildren.forEach { walk(it) }
        }
        walk(this)
        return tree.toList()
    }
    /** For a materialized view: the query it stores, whether it has been populated, and the relations that query reads. Null for an ordinary table. */
    @Volatile var matviewQuery: Statement.Select? = null
    @Volatile var populated = true
    @Volatile var matviewDeps: Set<Relation> = emptySet()
    /** As [View.bindings], for the query of a materialized view. */
    @Volatile var matviewBindings: Map<Pair<String?, String>, Relation> = emptyMap()
    val matviewColumnAliases = HashMap<Relation, Map<String, String>>()
    val foreignKeys = ArrayList<ForeignKey>()
    val checks = ArrayList<CheckConstraint>()
    /** Non-unique indexes: recorded so DROP INDEX and the catalog see them; they change no results (scans are not index-driven yet). */
    val plainIndexes = LinkedHashMap<String, List<Int>>()
    /** What a plain (non-unique) index with expressions or a predicate was made from: its keys and predicate, for the definition (such an index keeps no entries of its own). */
    val plainDefs = java.util.concurrent.ConcurrentHashMap<String, Pair<List<Expr>, Expr?>>()
    /** The equality lookup behind each plain index: name -> key (the indexed columns' values) -> every version that ever had that key. NULL keys are not indexed (`= NULL` never matches). */
    internal val plainData = ConcurrentHashMap<String, ConcurrentHashMap<List<Any?>, MutableList<RowVersion>>>()

    /** Adds [v] under [key], tolerating a concurrent vacuum that detaches an emptied list. */
    internal fun addToIndex(m: ConcurrentHashMap<List<Any?>, MutableList<RowVersion>>, key: List<Any?>, v: RowVersion) {
        while (true) { val l = m.computeIfAbsent(key) { ArrayList() }; synchronized(l) { if (m[key] === l) { l += v; return } } }
    }
    private fun keyOfColumns(cols: List<Int>, vals: Array<Any?>): List<Any?>? { val k = cols.map { vals[it] }; return if (k.any { it == null }) null else k.map { com.sunbeamforce.lethe.engine.types.TypeSupport.key(it) } }
    internal fun addToPlainIndexes(v: RowVersion) { for ((n, cols) in plainIndexes) { val key = keyOfColumns(cols, v.values) ?: continue; addToIndex(plainData.getOrPut(n) { ConcurrentHashMap() }, key, v) } }
    /** (Re)builds the lookup of plain index [name] from every version in the heap. */
    internal fun rebuildPlainIndex(name: String) {
        val cols = plainIndexes[name] ?: return
        val m = ConcurrentHashMap<List<Any?>, MutableList<RowVersion>>()
        for (v in data.scan()) { val key = keyOfColumns(cols, v.values) ?: continue; addToIndex(m, key, v) }
        plainData[name] = m
    }
    fun columnIndex(name: String): Int = columns.indexOfFirst { it.name == name }

    /** The columns ALTER TABLE ... DROP COLUMN took out: the server keeps their numbers, so later columns keep theirs. */
    val dropped = java.util.concurrent.CopyOnWriteArrayList<DroppedColumn>()

    /** The `attnum` of the live column at [index]: its position, counting the numbers dropped columns still hold. */
    fun attnum(index: Int): Int {
        var number = 0
        var live = -1
        while (live < index) {
            number++
            if (dropped.none { it.attnum == number }) live++
        }
        return number
    }

    /** The attribute count `pg_class.relnatts` shows: live and dropped columns. */
    fun attributeCount(): Int = columns.size + dropped.size

    /** Cleans the heap (see [TableData.vacuum]) and takes the removed versions out of the unique-key indexes; returns how many were removed. */
    fun vacuum(mgr: com.sunbeamforce.lethe.engine.storage.TransactionManager, horizon: Long): Int {
        val removed = data.vacuum(mgr, horizon)
        if (removed.isNotEmpty()) {
            val gone = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RowVersion, Boolean>()).also { it.addAll(removed) }
            for (c in constraints) for ((k, l) in c.index.entries.toList()) synchronized(l) { l.removeAll { it in gone }; if (l.isEmpty()) c.index.remove(k, l) }
            for (c in exclusions) for ((k, l) in c.index.entries.toList()) synchronized(l) { l.removeAll { it in gone }; if (l.isEmpty()) c.index.remove(k, l) }
            for (m in plainData.values) for ((k, l) in m.entries.toList()) synchronized(l) { l.removeAll { it in gone }; if (l.isEmpty()) m.remove(k, l) }
        }
        return removed.size
    }
    override fun rows(session: EngineSession, snapshot: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Array<Any?>> = data.scan().filter { session.tick(); it.visibleTo(snapshot) }.map { it.values }
}

/** A user-defined aggregate: the transition function [sfunc] folds each input row into a value of [stateType] (starting from [initcond], which may be NULL), [finalfunc] turns the last state into the result. */
internal class UserAggregate(val schema: String, val name: String, val argTypes: List<PgType>, val sfunc: String, val stateType: PgType, val initcond: String?, val finalfunc: String?)

/** One database: schemas of tables and sequences, and the transaction manager they share. DDL takes effect immediately and is undone if its transaction aborts. */
internal class Database(public val name: String = "lethe") {
    /** Roles created with CREATE ROLE (privileges are not enforced) and installed extensions with their versions (plpgsql ships with every database). */
    internal val roles: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** What CREATE ROLE and ALTER ROLE set on the roles above. */
    internal val roleAttrs = ConcurrentHashMap<String, RoleAttrs>()
    /** `ALTER ROLE/DATABASE ... SET`: parameter defaults by (role, database); an empty string stands for "all". Applied when a session starts. */
    internal val settingDefaults = ConcurrentHashMap<Pair<String, String>, LinkedHashMap<String, String>>()
    /** `ALTER SYSTEM`: written to the automatic configuration; it reaches new sessions after `pg_reload_conf()` copies it to [liveConf]. */
    internal val autoConf = ConcurrentHashMap<String, String>()
    internal val liveConf = ConcurrentHashMap<String, String>()
    internal val extensions = ConcurrentHashMap<String, String>().apply { put("plpgsql", "1.0") }
    internal val transactions = TransactionManager()
    /** The sessions connected to this database, by backend pid (for `pg_stat_activity`, `pg_locks` and `pg_backend_pid()`). */
    internal val sessions = ConcurrentHashMap<Int, EngineSession>()
    /** Serialises deadlock checks, so the first session to find a cycle is removed from the wait graph before another one looks. */
    internal val deadlockMonitor = Any()
    /** The session whose statement is running on this thread: what it can see of uncommitted DDL (its own) is decided by it. */
    internal val viewer = ThreadLocal<EngineSession?>()
    private val tables = ConcurrentHashMap<Pair<String, String>, Table>()
    private val sequences = ConcurrentHashMap<Pair<String, String>, Sequence>()
    private val views = ConcurrentHashMap<Pair<String, String>, View>()
    private val enums = ConcurrentHashMap<Pair<String, String>, com.sunbeamforce.lethe.engine.types.EnumType>()
    private val domains = ConcurrentHashMap<Pair<String, String>, com.sunbeamforce.lethe.engine.types.DomainType>()
    private fun visible(d: com.sunbeamforce.lethe.engine.types.DomainType?): com.sunbeamforce.lethe.engine.types.DomainType? = d?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    /** A domain by name as written (`posint` or `public.posint`). */
    internal fun domainType(name: String): com.sunbeamforce.lethe.engine.types.DomainType? { val i = name.indexOf('.'); return if (i < 0) visible(domains["public" to name]) else visible(domains[name.substring(0, i) to name.substring(i + 1)]) }
    internal fun domainIn(schema: String, name: String) = visible(domains[schema to name])
    internal fun allDomains(): List<com.sunbeamforce.lethe.engine.types.DomainType> = domains.values.mapNotNull { visible(it) }
    internal fun addDomain(d: com.sunbeamforce.lethe.engine.types.DomainType) { oidOf(d); if (d.owner.isEmpty()) { d.owner = creatingRole(); d.acl = initialAcl('T', d.owner, d.schema) }; if (domains.putIfAbsent(d.schema to d.name, d) != null) throw PgException("42710", "type \"${d.name}\" already exists") }
    internal fun dropDomain(d: com.sunbeamforce.lethe.engine.types.DomainType) { domains.remove(d.schema to d.name, d) }
    private val functions = ConcurrentHashMap<Pair<String, String>, java.util.concurrent.CopyOnWriteArrayList<UserFunction>>()
    /** The owner of each schema made in this database (`public` belongs to `pg_database_owner`, the system schemas to the bootstrap role). */
    internal val schemaOwners = ConcurrentHashMap<String, String>()
    internal val schemaStamp = ConcurrentHashMap<String, Long>()
    /** A number that grows with every object made (the order the server lists dependent objects in). */
    internal @Synchronized fun stamp(): Long = nextOid++
    internal fun schemaOwner(name: String): String = schemaOwners[name] ?: if (name == "public") "pg_database_owner" else "postgres"
    /** The role that creates what is added now: the current role of the session running the statement, as the server's `current_user`. */
    /** Role memberships (`GRANT role TO member`), the privileges `ALTER DEFAULT PRIVILEGES` set, and the access lists of schemas and of this database. */
    internal val memberships = java.util.concurrent.CopyOnWriteArrayList<Membership>()
    internal val defaultAcls = java.util.concurrent.CopyOnWriteArrayList<DefaultAcl>()
    internal val schemaAcls = ConcurrentHashMap<String, List<AclEntry>>().also { it["public"] = listOf(AclEntry("pg_database_owner", "pg_database_owner", "UC", ""), AclEntry("", "pg_database_owner", "U", "")); it["pg_catalog"] = listOf(AclEntry("postgres", "postgres", "UC", ""), AclEntry("", "postgres", "U", "")); it["information_schema"] = listOf(AclEntry("postgres", "postgres", "UC", ""), AclEntry("", "postgres", "U", "")) }
    internal val databaseAcls = ConcurrentHashMap<String, List<AclEntry>>()
    /** A superuser (and the bootstrap role, which is any name that is not a created role) passes every privilege check. */
    internal fun isSuper(name: String) = name !in roles || roleAttrs[name]?.superuser == true
    private fun closure(role: String, via: (Membership) -> Boolean): Set<String> {
        val out = linkedSetOf(role); val todo = ArrayDeque(listOf(role))
        while (todo.isNotEmpty()) { val r = todo.removeFirst(); for (m in memberships) if (m.member == r && via(m) && out.add(m.role)) todo += m.role }
        return out
    }
    /** The roles whose privileges [role] has: itself and those it is a member of through grants that inherit. */
    internal fun inheritedRoles(role: String): Set<String> = closure(role) { it.inherit }
    /** The roles [role] may `SET ROLE` to (through grants with the SET option), itself included. */
    internal fun settableRoles(role: String): Set<String> = closure(role) { it.set }
    /** The roles [role] is a member of, however the grant is set up. */
    internal fun memberOf(role: String): Set<String> = closure(role) { true }
    /** The access list a new object of [kind] made by [owner] in [schema] starts with: null (the default) unless `ALTER DEFAULT PRIVILEGES` says otherwise. */
    internal fun initialAcl(kind: Char, owner: String, schema: String?): List<AclEntry>? {
        val global = defaultAcls.firstOrNull { it.role == owner && it.schema == null && it.kind == kind }
        val local = if (schema == null) null else defaultAcls.firstOrNull { it.role == owner && it.schema == schema && it.kind == kind }
        if (global == null && local == null) return null
        var acl = global?.acl ?: Acls.default(kind, owner)
        for (e in local?.acl ?: emptyList()) { acl = Acls.grant(acl, e.grantee, e.grantor, e.privs, false); if (e.grantable.isNotEmpty()) acl = Acls.grant(acl, e.grantee, e.grantor, e.grantable, true) }
        return acl
    }
    private fun creatingRole(): String = viewer.get()?.currentUserName() ?: ""
    private val roleOids = ConcurrentHashMap<String, Long>()
    private var nextRoleOid = 16384L + 100000L
    /** A stable oid for a role name: 0 for `public`, 10 for a name that is not a role (the bootstrap superuser), otherwise allocated on first use. */
    internal @Synchronized fun roleOid(name: String): Long = if (name == "public") 0L else if (name == "pg_database_owner") 6171L else if (name !in roles) 10L else roleOids.getOrPut(name) { nextRoleOid++ }
    /** Renames a schema: everything in it moves to the new name, and the owner, access list, default privileges and comments follow. */
    internal fun renameSchema(old: String, new: String) {
        fun <T> rekey(m: ConcurrentHashMap<Pair<String, String>, T>, setSchema: (T) -> Unit) { for (k in m.keys.filter { it.first == old }) { val v = m.remove(k)!!; setSchema(v); m[new to k.second] = v } }
        rekey(tables) { it.schema = new }; rekey(views) { it.schema = new }; rekey(enums) { it.schema = new }; rekey(domains) { it.schema = new }
        for (k in sequences.keys.filter { it.first == old }) sequences.remove(k)?.let { sequences[new to k.second] = it }
        for (k in functions.keys.filter { it.first == old }) functions.remove(k)?.let { l -> l.forEach { it.schema = new }; functions[new to k.second] = l }
        schemas.remove(old); schemas.add(new)
        schemaOwners.remove(old)?.let { schemaOwners[new] = it }; schemaAcls.remove(old)?.let { schemaAcls[new] = it }; schemaStamp.remove(old)?.let { schemaStamp[new] = it }
        val ds = defaultAcls.toList(); defaultAcls.clear(); ds.forEach { defaultAcls.add(if (it.schema == old) it.copy(schema = new) else it) }
    }

    /** Gives a role a new name everywhere the name is kept: owners, access lists, memberships, default privileges, policies, per-role settings. */
    internal fun renameRole(old: String, new: String) {
        fun r(x: String) = if (x == old) new else x
        fun acl(l: List<AclEntry>?) = l?.map { it.copy(grantee = r(it.grantee), grantor = r(it.grantor)) }
        roles.remove(old); roles.add(new); roleAttrs.remove(old)?.let { roleAttrs[new] = it }
        synchronized(this) { roleOids.remove(old)?.let { roleOids[new] = it } }
        val ms = memberships.toList(); memberships.clear(); ms.forEach { memberships.add(it.copy(role = r(it.role), member = r(it.member), grantor = r(it.grantor))) }
        val ds = defaultAcls.toList(); defaultAcls.clear(); ds.forEach { defaultAcls.add(it.copy(role = r(it.role), acl = acl(it.acl)!!)) }
        for (t in allTables()) { t.owner = r(t.owner); t.acl = acl(t.acl); for (k in t.columnAcls.keys.toList()) t.columnAcls[k] = acl(t.columnAcls[k])!!; t.policies.forEach { p -> p.roles = p.roles.map(::r) } }
        for (v in allViews()) { v.owner = r(v.owner); v.acl = acl(v.acl); for (k in v.columnAcls.keys.toList()) v.columnAcls[k] = acl(v.columnAcls[k])!! }
        for ((_, q) in allSequences()) { q.owner = r(q.owner); q.acl = acl(q.acl) }
        for (f in allFunctions()) { f.owner = r(f.owner); f.acl = acl(f.acl) }
        for (e in allEnums()) { e.owner = r(e.owner); e.acl = acl(e.acl) }
        for (d in allDomains()) { d.owner = r(d.owner); d.acl = acl(d.acl) }
        for (k in schemaOwners.keys.toList()) schemaOwners[k] = r(schemaOwners[k]!!)
        for (k in schemaAcls.keys.toList()) schemaAcls[k] = acl(schemaAcls[k])!!
        for (k in databaseAcls.keys.toList()) databaseAcls[k] = acl(databaseAcls[k])!!
        for (k in settingDefaults.keys.toList()) if (k.first == old) settingDefaults.remove(k)?.let { settingDefaults[Pair(new, k.second)] = it }
    }
    internal fun roleNameOf(oid: Long): String? = roleOids.entries.firstOrNull { it.value == oid }?.key
    private val schemas = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>()).also { it += "public"; it += "pg_catalog"; it += "information_schema" }

    internal val advisory = AdvisoryLocks(transactions)
    internal val tableLocks = TableLocks(transactions)
    internal val ssi = Ssi(this)
    internal val notifier = Notifier()
    /** `COMMENT ON` texts by object type and name (kept for `pg_description`; nothing reads them yet). */
    internal val comments = ConcurrentHashMap<String, String>()
    /** On-demand failures for testing error handling (see [Faults]). */
    internal val faults = Faults()
    /** Row versions created (or replaced) since the last cleanup, and how many live rows existed after it: cleanup runs once the writes outnumber the live rows (and are at least 10,000). */
    internal val versionsWritten = java.util.concurrent.atomic.AtomicLong()
    /** Row versions created or deleted since the database started (never reset): what tells a snapshot restore whether anything changed. */
    internal val totalWrites = java.util.concurrent.atomic.AtomicLong()
    /** The large objects of this database (`lo_creat`, `pg_largeobject`). */
    internal val largeObjects = LargeObjectStore()
    internal fun noteWrite() { versionsWritten.incrementAndGet(); totalWrites.incrementAndGet() }
    @Volatile private var versionsAfterVacuum = 0L
    private val vacuumLock = Any()

    internal fun vacuumDue(): Boolean = versionsWritten.get() >= maxOf(10_000L, versionsAfterVacuum)

    /** Removes dead row versions and forgets old transaction ids. Safe at any time: it only drops what no open statement or transaction can still see. */
    internal fun vacuum(): Int = synchronized(vacuumLock) {
        val horizon = transactions.horizon { sessions.values.map { it.pinnedHorizon } }
        var removed = 0; var left = 0L
        for (t in physicalTables()) { if (t.createdBy != 0L && t.createdBy < horizon && transactions.statusOf(t.createdBy) == TransactionManager.Status.COMMITTED) t.createdBy = 0; removed += t.vacuum(transactions, horizon); left += t.data.liveAfterVacuum }
        for (s in sequences.values) if (s.createdBy != 0L && s.createdBy < horizon && transactions.statusOf(s.createdBy) == TransactionManager.Status.COMMITTED) s.createdBy = 0
        transactions.forgetBelow(horizon)
        versionsAfterVacuum = left; versionsWritten.set(0)
        removed
    }
    /** Counts schema changes (DDL): a prepared statement analyzed under an older generation is analyzed again before it runs. */
    internal val schemaGeneration = java.util.concurrent.atomic.AtomicLong()
    // weak, so that a dropped table (a session's temporary tables above all) is not kept alive, with its rows, by its oid
    private val oids = java.util.WeakHashMap<Any, Long>()
    private var nextOid = 16384L
    /** Where the catalog rows of each installed extension start (`CREATE EXTENSION` reserves a block of oids for them). */
    internal val extensionBases = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Foreign-data wrappers, servers and user mappings. */
    internal val foreign = ForeignDataStore()
    internal val publications = PublicationStore()
    internal @Synchronized fun reserveOids(n: Int): Long { val at = nextOid; nextOid += n; return at }
    /** A stable object identifier for a catalog object (table, sequence, constraint, index), allocated on first use. */
    internal @Synchronized fun oidOf(o: Any): Long =
        if (o is Pair<*, *>) pairOids.getOrPut(o.first!!) { HashMap() }.getOrPut(o.second!!) { nextOid++ }          // a Pair is made afresh for each call, so a weak key on the Pair itself would forget it at once
        else oids.getOrPut(o) { nextOid++ }
    private val pairOids = java.util.WeakHashMap<Any, HashMap<Any, Long>>()

    /** An object created by a transaction that has not committed is seen only by that transaction. */
    private fun creatorCommittedOrMine(createdBy: Long, clear: () -> Unit): Boolean {
        if (createdBy == 0L) return true
        if (viewer.get()?.isOwn(createdBy) == true) return true
        return (transactions.statusOf(createdBy) == TransactionManager.Status.COMMITTED).also { if (it) clear() }
    }
    private fun visible(t: Table?): Table? = t?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    private fun visible(s: Sequence?): Sequence? = s?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }

    private fun visible(v: View?): View? = v?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    /** Range types made with CREATE TYPE ... AS RANGE, by name, and the multirange type that came with each. */
    private val customRanges = ConcurrentHashMap<Pair<String, String>, com.sunbeamforce.lethe.engine.types.RangeType>()
    private fun visibleRange(r: com.sunbeamforce.lethe.engine.types.RangeType?): com.sunbeamforce.lethe.engine.types.RangeType? = r?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0; it.multirange.createdBy = 0 } }
    internal fun addRange(t: com.sunbeamforce.lethe.engine.types.RangeType) { if (customRanges.putIfAbsent(t.schema to t.name, t) != null) throw PgException("42710", "type \"${t.name}\" already exists") }
    internal fun dropRange(t: com.sunbeamforce.lethe.engine.types.RangeType) { customRanges.remove(t.schema to t.name, t) }
    internal fun customRangeIn(schema: String, name: String) = visibleRange(customRanges[schema to name]) ?: customRanges.values.firstOrNull { it.schema == schema && it.multirange.name == name }?.let { visibleRange(it) }
    /** A user range type or multirange type by name as written; for a multirange the type is returned through [multirange]. */
    internal fun rangeTypeNamed(name: String): com.sunbeamforce.lethe.engine.types.PgType? {
        val n = name.substringAfterLast('.'); val schema = if (name.contains('.')) name.substringBefore('.') else "public"
        customRanges[schema to n]?.let { r -> visibleRange(r)?.let { return it } }
        return customRanges.values.firstOrNull { it.schema == schema && it.multirange.name == n }?.let { r -> visibleRange(r)?.multirange }
    }
    internal fun allCustomRanges(): List<com.sunbeamforce.lethe.engine.types.RangeType> = customRanges.values.mapNotNull { visibleRange(it) }

    private val composites = ConcurrentHashMap<Pair<String, String>, com.sunbeamforce.lethe.engine.types.RecordType>()
    private fun visible(r: com.sunbeamforce.lethe.engine.types.RecordType?): com.sunbeamforce.lethe.engine.types.RecordType? = r?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    internal fun compositeType(name: String): com.sunbeamforce.lethe.engine.types.RecordType? { val i = name.indexOf('.'); return if (i < 0) visible(composites["public" to name]) else visible(composites[name.substring(0, i) to name.substring(i + 1)]) }
    internal fun compositeIn(schema: String, name: String) = visible(composites[schema to name])
    internal fun allComposites(): List<com.sunbeamforce.lethe.engine.types.RecordType> = composites.values.mapNotNull { visible(it) }
    internal fun addComposite(t: com.sunbeamforce.lethe.engine.types.RecordType) { if (composites.putIfAbsent(t.schema to t.typeName!!, t) != null) throw PgException("42710", "type \"${t.typeName}\" already exists") }
    internal fun dropComposite(t: com.sunbeamforce.lethe.engine.types.RecordType) { composites.remove(t.schema to t.typeName!!, t) }
    private fun visible(e: com.sunbeamforce.lethe.engine.types.EnumType?): com.sunbeamforce.lethe.engine.types.EnumType? = e?.takeIf { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    /** An enum type by name as written (`mood` or `public.mood`). */
    internal fun enumType(name: String): com.sunbeamforce.lethe.engine.types.EnumType? {
        val i = name.indexOf('.')
        return if (i < 0) visible(enums["public" to name]) else visible(enums[name.substring(0, i) to name.substring(i + 1)])
    }
    internal fun enumTypeIn(schema: String, name: String) = visible(enums[schema to name])
    internal fun allEnums(): List<com.sunbeamforce.lethe.engine.types.EnumType> = enums.values.mapNotNull { visible(it) }
    internal fun addEnum(t: com.sunbeamforce.lethe.engine.types.EnumType) { oidOf(t); if (t.owner.isEmpty()) { t.owner = creatingRole(); t.acl = initialAcl('T', t.owner, t.schema) }; if (enums.putIfAbsent(t.schema to t.name, t) != null) throw PgException("42710", "type \"${t.name}\" already exists") }
    internal fun dropEnum(t: com.sunbeamforce.lethe.engine.types.EnumType) { enums.remove(t.schema to t.name, t) }
    internal @Synchronized fun allocateOid(): Int = (nextOid++).toInt()
    internal fun functionsNamed(schema: String, name: String): List<UserFunction> = functions[schema to name].orEmpty().filter { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    internal fun allFunctions(): List<UserFunction> = functions.values.flatten().filter { creatorCommittedOrMine(it.createdBy) { it.createdBy = 0 } }
    internal fun addFunction(f: UserFunction) { oidOf(f); if (f.owner.isEmpty()) { f.owner = creatingRole(); f.acl = initialAcl('f', f.owner, f.schema) }; functions.computeIfAbsent(f.schema to f.name) { java.util.concurrent.CopyOnWriteArrayList() } += f }
    internal fun removeFunction(f: UserFunction) { functions[f.schema to f.name]?.remove(f) }
    /** Text search configurations made with CREATE TEXT SEARCH CONFIGURATION, in creation order. */
    private val userTsConfigs = java.util.concurrent.CopyOnWriteArrayList<UserTsConfig>()
    internal fun allTsConfigs(): List<UserTsConfig> = userTsConfigs.toList()
    internal fun addTsConfig(c: UserTsConfig) { oidOf(c); userTsConfigs += c }
    internal fun removeTsConfig(c: UserTsConfig) { userTsConfigs.remove(c) }

    /** Casts made with CREATE CAST, in creation order. */
    private val userCasts = java.util.concurrent.CopyOnWriteArrayList<UserCast>()
    internal fun allCasts(): List<UserCast> = userCasts.toList()
    internal fun addCast(c: UserCast) { oidOf(c); userCasts += c }
    internal fun removeCast(c: UserCast) { userCasts.remove(c) }

    /** Operators made with CREATE OPERATOR, in creation order. */
    private val userOperators = java.util.concurrent.CopyOnWriteArrayList<UserOperator>()
    internal fun allOperators(): List<UserOperator> = userOperators.toList()
    internal fun addOperator(o: UserOperator) { oidOf(o); userOperators += o }
    internal fun removeOperator(o: UserOperator) { userOperators.remove(o) }
    internal fun operatorsUsing(fn: UserFunction): List<UserOperator> = userOperators.filter { it.function === fn }

    /** Collations made with CREATE COLLATION, in creation order. */
    private val userCollations = java.util.concurrent.CopyOnWriteArrayList<UserCollation>()
    internal fun allCollations(): List<UserCollation> = userCollations.toList()
    internal fun addCollation(c: UserCollation) { oidOf(c); if (c.owner.isEmpty()) c.owner = creatingRole(); userCollations += c }
    internal fun removeCollation(c: UserCollation) { userCollations.remove(c) }

    /** Extended statistics objects (`CREATE STATISTICS`), in creation order. */
    private val statistics = java.util.concurrent.CopyOnWriteArrayList<StatsObject>()
    internal fun allStatistics(): List<StatsObject> = statistics.toList()
    internal fun addStatistics(o: StatsObject) { oidOf(o); statistics += o }
    internal fun removeStatistics(o: StatsObject) { statistics.remove(o) }

    /** User-defined aggregates (`CREATE AGGREGATE`), by schema and name. */
    private val aggregates = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, java.util.concurrent.CopyOnWriteArrayList<UserAggregate>>()
    internal fun aggregatesNamed(schema: String, name: String): List<UserAggregate> = aggregates[schema to name].orEmpty()
    internal fun allAggregates(): List<UserAggregate> = aggregates.values.flatten()
    internal fun anyAggregateNamed(name: String): Boolean = aggregates.keys.any { it.second == name && aggregates[it]?.isNotEmpty() == true }
    internal fun addAggregate(a: UserAggregate) { aggregates.computeIfAbsent(a.schema to a.name) { java.util.concurrent.CopyOnWriteArrayList() } += a }
    internal fun removeAggregate(a: UserAggregate) { aggregates[a.schema to a.name]?.remove(a) }
    internal fun replaceFunction(old: UserFunction, new: UserFunction) { new.owner = old.owner; val l = functions[old.schema to old.name]; if (l != null) { val i = l.indexOf(old); if (i >= 0) l[i] = new else l += new } else addFunction(new) }
    internal fun view(schema: String, name: String): View? = visible(views[schema to name])
    internal fun allViews(): List<View> = views.values.mapNotNull { visible(it) }
    internal fun addView(v: View) { oidOf(v); if (v.owner.isEmpty()) { v.owner = creatingRole(); v.acl = initialAcl('r', v.owner, v.schema) }; if (views.putIfAbsent(v.schema to v.name, v) != null) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${v.name}\" already exists") }
    internal fun dropView(v: View) { views.remove(v.schema to v.name, v) }
    internal fun renameView(v: View, newName: String) { views.remove(v.schema to v.name); v.name = newName; views[v.schema to newName] = v }
    /**
     * Puts [new] in the place of [old] (`CREATE OR REPLACE VIEW`, and its undo with the two swapped). Every view and materialized view that read [old] now reads [new], so they keep
     * their dependency and a later `DROP ... CASCADE` of the view still finds them.
     */
    internal fun replaceView(old: View, new: View) {
        views[old.schema to old.name] = new
        fun <T> swap(m: Map<Relation, T>): Map<Relation, T> = m.entries.associate { (k, v) -> (if (k === old) new else k) to v }
        for (v in views.values) {
            if (v === new || old !in v.dependsOn) continue
            v.dependsOn = v.dependsOn.map { if (it === old) new else it }.toSet()
            v.bindings = v.bindings.mapValues { (_, r) -> if (r === old) new else r }
            val moved = swap(v.columnAliases); v.columnAliases.clear(); v.columnAliases.putAll(moved)
        }
        for (tb in tables.values) {
            if (tb.matviewQuery == null || old !in tb.matviewDeps) continue
            tb.matviewDeps = tb.matviewDeps.map { if (it === old) new else it }.toSet()
            tb.matviewBindings = tb.matviewBindings.mapValues { (_, r) -> if (r === old) new else r }
            val moved = swap(tb.matviewColumnAliases); tb.matviewColumnAliases.clear(); tb.matviewColumnAliases.putAll(moved)
        }
    }
    /** Views whose query reads [r] (directly). */
    internal fun viewsReading(r: Relation): List<View> = allViews().filter { r in it.dependsOn }

    internal fun table(schema: String, name: String): Table? = visible(tables[schema to name])
    internal fun tablesIn(schema: String): List<Table> = tables.values.mapNotNull { visible(it) }.filter { it.schema == schema }.sortedBy { it.name }
    internal fun sequence(schema: String, name: String): Sequence? = visible(sequences[schema to name])
    /** Every table including ones whose creating transaction is still open (for cleanup, which must not skip them). */
    internal fun physicalTables(): List<Table> = tables.values.toList()
    internal fun hasSchema(name: String) = name in schemas
    internal fun addSchemaIfMissing(name: String) { if (schemas.add(name)) { val o = creatingRole(); schemaOwners[name] = o; schemaStamp[name] = stamp(); initialAcl('n', o, null)?.let { schemaAcls[name] = it } } }
    /** Removes every table, view and sequence of [schema] (a session's temporary objects when it ends or discards them). */
    internal fun dropAllIn(schema: String) {
        tables.keys.filter { it.first == schema }.forEach { tables.remove(it) }
        views.keys.filter { it.first == schema }.forEach { views.remove(it) }
        sequences.keys.filter { it.first == schema }.forEach { sequences.remove(it) }
        schemaGeneration.incrementAndGet()
    }
    internal fun removeSchema(name: String) { schemas -= name; schemaOwners.remove(name); schemaAcls.remove(name) }
    internal fun schemaNames(): List<String> = schemas.sorted()

    internal fun addTable(t: Table) { oidOf(t); if (t.owner.isEmpty()) { t.owner = creatingRole(); t.acl = initialAcl('r', t.owner, t.schema) }; if (tables.putIfAbsent(t.schema to t.name, t) != null) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${t.name}\" already exists") }
    internal fun dropTable(t: Table) { tables.remove(t.schema to t.name) }
    internal fun addSequence(schema: String, s: Sequence) { oidOf(s); if (s.owner.isEmpty()) { s.owner = creatingRole(); s.acl = initialAcl('S', s.owner, schema) }; if (sequences.putIfAbsent(schema to s.name, s) != null) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${s.name}\" already exists") }
    internal fun allTables(): List<Table> = tables.values.mapNotNull { visible(it) }
    internal fun allSequences(): List<Pair<String, Sequence>> = sequences.entries.mapNotNull { e -> visible(e.value)?.let { e.key.first to it } }
    internal fun renameTable(t: Table, newName: String) { tables.remove(t.schema to t.name); t.name = newName; tables[t.schema to newName] = t }
    internal fun dropSequence(schema: String, name: String) { sequences.remove(schema to name) }
    internal fun renameSequence(schema: String, s: Sequence, to: String) { sequences.remove(schema to s.name); s.name = to; sequences[schema to to] = s }
    /** `GRANT SET | ALTER SYSTEM ON PARAMETER x`: the access lists of configuration parameters, by lower-case name. */
    internal val parameterAcls = ConcurrentHashMap<String, List<AclEntry>>()

    init {          // the roles every database starts with, with the oids the server gives them
        for ((n, oid) in PREDEFINED_ROLES) { roles += n; roleAttrs[n] = RoleAttrs(); roleOids[n] = oid }
        for (m in listOf("pg_read_all_settings", "pg_read_all_stats", "pg_stat_scan_tables")) memberships.add(Membership(m, "pg_monitor", "postgres", false, true, true))
    }
    internal companion object {
        internal val PREDEFINED_ROLES = linkedMapOf("pg_monitor" to 3373L, "pg_read_all_settings" to 3374L, "pg_read_all_stats" to 3375L, "pg_stat_scan_tables" to 3377L, "pg_signal_backend" to 4200L, "pg_checkpoint" to 4544L, "pg_use_reserved_connections" to 4550L,
            "pg_read_server_files" to 4569L, "pg_write_server_files" to 4570L, "pg_execute_server_program" to 4571L, "pg_database_owner" to 6171L, "pg_read_all_data" to 6181L, "pg_write_all_data" to 6182L, "pg_create_subscription" to 6304L).also { if (PostgresVersion.default.isAtLeast17) it["pg_maintain"] = 6337L; if (PostgresVersion.default.major >= 18) it["pg_signal_autovacuum_worker"] = 6392L }
    }
}

/** A session's temporary objects live in the schema `pg_temp_<pid>`, in the same maps as everything else; the name is what says they are temporary. */
internal fun isTempSchema(name: String) = name.startsWith("pg_temp_") || name.startsWith("pg_toast_temp_")

/**
 * A row level security policy: [command] is ALL, SELECT, INSERT, UPDATE or DELETE, [roles] the role names it is for (`public` for everybody). The expressions are kept as written and analysed when
 * the policy is made; [usingText] and [checkText] are what pg_policies shows. [relations], [calls] and [columns] are what the policy reads, for the dependency rules (what cannot be dropped).
 */
internal class Policy(var name: String, val command: String, var permissive: Boolean, var roles: List<String>, var using: com.sunbeamforce.lethe.sql.Expr?, var check: com.sunbeamforce.lethe.sql.Expr?, var usingText: String?, var checkText: String?,
             var relations: Set<Relation>, var calls: List<Pair<com.sunbeamforce.lethe.sql.QName, Int>>, var columns: Set<String>)

/** The attributes of a role; a role made without options has the server's defaults (NOSUPERUSER, INHERIT, NOLOGIN, NOBYPASSRLS ...). */
internal data class RoleAttrs(val superuser: Boolean = false, val createDb: Boolean = false, val createRole: Boolean = false, val inherit: Boolean = true, val login: Boolean = false, val replication: Boolean = false, val bypassRls: Boolean = false,
                     /** The stored verifier (`md5...` or `SCRAM-SHA-256...`), null for none. */ val password: String? = null, /** VALID UNTIL as a timestamptz value, null for no limit. */ val validUntil: Any? = null, val connectionLimit: Int = -1) {
    fun with(o: com.sunbeamforce.lethe.sql.Statement.RoleOptions) = RoleAttrs(o.superuser ?: superuser, o.createDb ?: createDb, o.createRole ?: createRole, o.inherit ?: inherit, o.login ?: login, o.replication ?: replication, o.bypassRls ?: bypassRls, password, validUntil, o.connectionLimit ?: connectionLimit)
}

/** The collations Lethe knows by name (all order text bytewise; the name is kept and shown): `default`, `C`, `POSIX`, `ucs_basic` with the oids the server gives them, and a few more names that only have to exist. */
internal object Collations {
    private val oids = linkedMapOf("default" to 100L, "C" to 950L, "POSIX" to 951L, "ucs_basic" to 962L)
    private val others = setOf("en_US", "en_US.utf8", "und-x-icu")
    /** The collations the server has from the start, by name. */
    val builtin: Set<String> get() = oids.keys + others
    private fun session() = PlScopes.session.get()
    /** [name] as the catalog spells it, or null when no such collation exists (names are case sensitive, as in the server). A collation made with CREATE COLLATION is found in the session's database. */
    fun canonical(name: String): String? = if (name in oids || name in others) name else session()?.userCollation(name)?.let { c -> if (name.contains('.')) name else c.name }
    fun oid(name: String?): Long = if (name == null) 100L else oids[name] ?: session()?.userCollation(name)?.let { session()!!.db.oidOf(it) } ?: (16384L + (name.hashCode().toLong() and 0xFFFF))
    fun nameOf(oid: Long): String? = oids.entries.firstOrNull { it.value == oid }?.key ?: session()?.let { s -> s.db.allCollations().firstOrNull { s.db.oidOf(it) == oid }?.name }
    fun lookup(name: String): Long? = oids[name] ?: session()?.userCollation(name)?.let { session()!!.db.oidOf(it) }
}

/** A collation made with `CREATE COLLATION`: a name for one of the orderings Lethe has ([base] is `C` for byte order, `en_US` for the default order). */
internal class UserCollation(var schema: String, var name: String, var owner: String, val provider: Char, val collate: String, val ctype: String, val encoding: Int, val base: String, val version: String?)

/** The text search dictionaries `regdictionary` knows. */
internal object Dictionaries {
    /** The oids of the built-in dictionaries are assigned while the cluster is initialised and differ between releases. */
    private val oids get() = if (PostgresVersion.default.isAtLeast17) linkedMapOf("simple" to 3765L, "english_stem" to 13522L, "german_stem" to 13528L) else linkedMapOf("simple" to 3765L, "english_stem" to 13515L, "german_stem" to 13521L)
    fun lookup(name: String): Long? = oids[name]
    fun nameOf(oid: Long): String? = oids.entries.firstOrNull { it.value == oid }?.key
}

