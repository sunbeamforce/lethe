// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.RowVersion
import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.TypeRef
import com.sunbeamforce.lethe.sql.Statement as S

/** CREATE/DROP/ALTER TABLE, sequences, indexes and TRUNCATE. DDL applies immediately and is undone if its transaction aborts (not MVCC-versioned: other sessions see it at once). */
internal class Ddl(private val s: EngineSession) {
    private val db get() = s.db
    private val replicaIdentity = ReplicaIdentity(s)
    private val inheritance = Inheritance(s) { table, command -> applyAlter(table, command) }

    /** Postgres's name for an unnamed constraint or index: `table_columns_label`, shortened to 63 bytes by trimming the longer of the two leading parts. */
    private fun makeObjectName(name1: String, name2: String?, label: String): String {
        val overhead = label.length + 1 + (if (name2 != null) 1 else 0)
        val avail = 63 - overhead
        var n1 = name1.length; var n2 = name2?.length ?: 0
        while (n1 + n2 > avail) { if (n1 > n2) n1-- else n2-- }
        return name1.substring(0, n1) + (if (name2 != null) "_" + name2.substring(0, n2) else "") + "_" + label
    }

    private fun nameOf(t: Table, cols: List<Int>, suffix: String) = makeObjectName(t.name, cols.joinToString("_") { t.columns[it].name }, suffix)

    private fun colIdx(t: Table, n: String): Int = t.columnIndex(n).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" named in key does not exist") }

    // ---- CREATE TABLE -------------------------------------------------------------------------------------------------------------------

    fun createTable(st: S.CreateTable): Result {
        if (st.partitionBy != null && st.persistence == 'u' && s.engine.version.major >= 18) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "partitioned tables cannot be unlogged")
        if (st.partitionOf != null) return createPartition(st)
        val schema = s.createSchemaOf(st.name, st.persistence)
        if (db.table(schema, st.name.name) != null) {
            if (st.ifNotExists) return Result.Command("CREATE TABLE")
            throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.name.name}\" already exists")
        }
        val foreignServer = s.foreignTables.serverFor(st)
        val names = HashSet<String>()
        val analyzer = Analyzer(s.session)
        val seqs = ArrayList<Sequence>()
        val columns = ArrayList<Column>()
        val pos = IntArray(st.columns.size)                                      // where each written column ended up (LIKE columns may come before it)
        val likeSources = ArrayList<Triple<Relation, S.TableLike, Int>>()          // source, clause, index of its first column in the new table
        for (i in 0..st.columns.size) {
            for (l in st.likes.filter { it.at == i }) { val src = s.relationOf(l.table); likeSources += Triple(src, l, columns.size); columns += likeColumns(src, l, st.name.name, schema, seqs, names) }
            if (i < st.columns.size) {
                val c = st.columns[i]
                if (!names.add(c.name)) throw PgException(SqlState.DUPLICATE_COLUMN, "column \"${c.name}\" specified more than once")
                pos[i] = columns.size; columns += makeColumn(c, st.name.name, schema, analyzer, seqs)
            }
        }
        var inheritInfo: Inheritance.Info? = null
        val parents = inheritance.parentsNamed(st.inherits)
        if (parents.isNotEmpty()) {
            if (st.likes.isNotEmpty()) {
                throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "LIKE together with INHERITS is not supported yet")
            }
            val (merged, info) = inheritance.merge(parents, columns)
            columns.clear()
            columns += merged
            for (i in st.columns.indices) pos[i] = columns.indexOfFirst { it.name == st.columns[i].name }
            inheritInfo = info
        }
        val table = Table(schema, st.name.name, columns, ArrayList())
        if (foreignServer != null) s.foreignTables.mark(table, foreignServer, st)
        table.unlogged = st.persistence == 'u'
        if (isTempSchema(schema)) table.onCommit = st.onCommit ?: "PRESERVE"
        table.reservedNames = (st.columns.flatMap { listOfNotNull(it.pkName, it.uniqueName, it.checkName, it.references?.name) } + st.constraints.mapNotNull { c -> when (c) { is S.TableConstraint.PrimaryKey -> c.name; is S.TableConstraint.Unique -> c.name; is S.TableConstraint.Check -> c.name; is S.TableConstraint.ForeignKey -> c.name; else -> null } }).toSet()
        columns.forEach { c -> c.generated?.let { g -> analyzer.coerce(analyzer.bind(g, Queries.scopeOf(table, null)), c.type, assignment = true, what = "column \"${c.name}\"") } }
        // constraints (including those declared on columns)
        val pk = st.columns.indices.filter { st.columns[it].primaryKey }.map { pos[it] }.toMutableList()
        for (c in st.constraints) if (c is S.TableConstraint.PrimaryKey) { pk.clear(); pk += c.columns.map { colIdx(table, it) } }
        val pkName = st.constraints.filterIsInstance<S.TableConstraint.PrimaryKey>().firstOrNull()?.name ?: st.columns.firstOrNull { it.primaryKey }?.pkName
        if (pk.isNotEmpty()) { val pkCon = st.constraints.filterIsInstance<S.TableConstraint.PrimaryKey>().firstOrNull(); val pkCol = st.columns.firstOrNull { it.primaryKey }
            table.constraints += UniqueConstraint(pkName ?: freeKeyName(schema, makeObjectName(table.name, null, "pkey"), table), pk.toList(), true, deferrable = pkCon?.deferrable ?: pkCol?.keyDeferrable ?: false, initiallyDeferred = pkCon?.initiallyDeferred ?: pkCol?.keyInitiallyDeferred ?: false); makeNotNull(table, pk) }
        st.columns.forEachIndexed { i, c -> if (c.unique) table.constraints += UniqueConstraint(c.uniqueName ?: freeKeyName(schema, makeObjectName(table.name, c.name, "key"), table), listOf(pos[i]), false, deferrable = c.keyDeferrable, initiallyDeferred = c.keyInitiallyDeferred) }
        for (c in st.constraints) if (c is S.TableConstraint.Unique) table.constraints += UniqueConstraint(c.name ?: freeKeyName(schema, nameOf(table, c.columns.map { colIdx(table, it) }, "key"), table), c.columns.map { colIdx(table, it) }, false, deferrable = c.deferrable, initiallyDeferred = c.initiallyDeferred)
        st.columns.forEachIndexed { i, c ->
            c.check?.let { table.checks += CheckConstraint(c.checkName ?: freeConstraintName(table, makeObjectName(table.name, c.name, "check")), it) }
            c.references?.let { addForeignKey(table, it, db, selfTable = table) }
        }
        for (c in st.constraints) when (c) {
            is S.TableConstraint.Check -> table.checks += CheckConstraint(c.name ?: freeConstraintName(table, firstColumn(c.expr).let { fc -> if (fc == null) makeObjectName(table.name, null, "check") else makeObjectName(table.name, fc, "check") }), c.expr)
            is S.TableConstraint.ForeignKey -> addForeignKey(table, c, db, selfTable = table)
            is S.TableConstraint.Exclusion -> addExclusion(table, c)
            else -> {}
        }
        for ((src, l, base) in likeSources) likeConstraints(table, src, l, base)
        table.reservedNames = emptySet()
        // two unique or primary key constraints of one name collide as indexes (42P07, as the server says) before the general rule below applies
        val keyNames = HashSet<String>()
        for (c in table.constraints) if (!keyNames.add(c.name) || relationNameTaken(schema, c.name) || c.name == table.name) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${c.name}\" already exists")
        run {   // a constraint name is used once per table, whatever the kind of constraint
            val seen = HashSet<String>()
            for (n in constraintNames(table)) if (!seen.add(n)) throw PgException("42710", if (table.checks.count { it.name == n } > 1) "check constraint \"$n\" already exists" else "constraint \"$n\" for relation \"${table.name}\" already exists")
        }
        st.partitionBy?.let { pb ->
            table.partitionKey = PartitionKey(pb.strategy, pb.columns.map { colIdx(table, it) })
            for (c in table.constraints) requireKey(table, c)
        }
        table.createdBy = s.topXid
        seqs.forEach { it.createdBy = s.topXid }
        inheritInfo?.let { inheritance.link(table, parents, it) }
        db.addTable(table)
        st.columns.forEach { c -> c.notNullName?.let { n -> if (c.notNull) table.notNullNames[c.name] = n } }
        if (keepsNotNullNames) for ((src, _, _) in likeSources) (src as? Table)?.notNullNames?.forEach { (column, name) ->          // LIKE copies a NOT NULL constraint with its name
            if (table.columns.any { it.name == column && it.notNull } && !table.notNullNames.containsKey(column)) table.notNullNames[column] = name
        }
        syncNotNull(table)
        if (table.onCommit == "DELETE" || table.onCommit == "DROP") s.registerOnCommit(table)
        seqs.forEach { db.addSequence(schema, it); table.ownedSequences += it }
        s.undo += { db.dropTable(table); seqs.forEach { db.dropSequence(schema, it.name) } }
        db.table(schema, st.name.name)?.let { nt -> for (n in nt.indexNames()) nt.indexRel[n] = 1 to 0f }          // an index made with an empty table starts at one page and no rows
                return Result.Command("CREATE TABLE")
    }

    /** The column an unnamed CHECK is named after: Postgres uses it when the expression reads exactly one column, otherwise the name is just `table_check`. */
    private fun firstColumn(e: Expr): String? = columnsOf(e).distinct().singleOrNull()

    private fun columnsOf(e: Expr): List<String> = when (e) {
        is Expr.ColumnRef -> listOf(e.name)
        is Expr.Binary -> columnsOf(e.left) + columnsOf(e.right)
        is Expr.Unary -> columnsOf(e.arg); is Expr.Not -> columnsOf(e.arg); is Expr.IsNull -> columnsOf(e.arg); is Expr.Cast -> columnsOf(e.arg)
        is Expr.And -> e.args.flatMap(::columnsOf); is Expr.Or -> e.args.flatMap(::columnsOf)
        is Expr.In -> columnsOf(e.arg) + e.values.flatMap(::columnsOf); is Expr.Like -> columnsOf(e.arg) + columnsOf(e.pattern)
        is Expr.Call -> e.args.flatMap(::columnsOf); is Expr.Coalesce -> e.args.flatMap(::columnsOf)
        else -> emptyList()
    }

    // ---- NOT NULL as a named constraint (PostgreSQL 18 and later) -------------------------------------------------------------------

    private val keepsNotNullNames: Boolean get() = s.engine.version.major >= 18

    /** True when a constraint called [name] exists on any table of [schema] (constraint names are unique within a schema's catalog scan, as ChooseConstraintName checks them). */
    private fun constraintNameTaken(schema: String, name: String): Boolean = db.allTables().any { t ->
        t.schema == schema && (t.constraints.any { !it.isIndex && it.name == name } || t.checks.any { it.name == name } || t.foreignKeys.any { it.name == name } ||
            t.exclusions.any { it.name == name } || t.notNullNames.containsValue(name))
    }

    /**
     * Gives every NOT NULL column of [t] its constraint name and drops the names of columns that are no longer NOT NULL. A new name is `table_column_not_null`, numbered
     * when another constraint of the schema has it; a partition takes its parent's name for a column the parent has NOT NULL too.
     */
    internal fun syncNotNull(t: Table) {
        if (!keepsNotNullNames) return
        val before = LinkedHashMap(t.notNullNames)
        t.notNullNames.keys.retainAll(t.columns.filter { it.notNull }.map { it.name }.toSet())
        for (c in t.columns) if (c.notNull && c.name !in t.notNullNames) {
            val parents = listOfNotNull(t.partitionParent) + t.inheritParents
            val parent = parents.firstOrNull { p -> p.columns.any { it.name == c.name && it.notNull } }
            val inherited = parent?.notNullNames?.get(c.name)
            if (inherited != null) { t.notNullNames[c.name] = inherited; continue }
            var n = 0; var name: String
            do { name = makeObjectName(t.name, c.name, if (n == 0) "not_null" else "not_null$n"); n++ } while (constraintNameTaken(t.schema, name))
            t.notNullNames[c.name] = name
        }
        if (t.notNullNames != before) s.undo += { t.notNullNames.clear(); t.notNullNames.putAll(before) }
    }

    private fun makeNotNull(t: Table, cols: List<Int>) { t.columns = t.columns.mapIndexed { i, c -> if (i in cols && !c.notNull) c.copy(notNull = true) else c } }

    /** The sequence data type a serial or identity column of this integer type uses. */
    private fun sequenceTypeOf(t: PgType): String = when (t) { Int2 -> "smallint"; Int4 -> "integer"; else -> "bigint" }

    /** A name for a new relation next to [base]: [base] itself when free, otherwise `base1`, `base2` ... as the server picks it (relations share one namespace per schema). */
    /** Every constraint name of [t], whatever the kind: they share one namespace per table. */
    private fun constraintNames(t: Table): List<String> = t.constraints.filter { !it.isIndex }.map { it.name } + t.foreignKeys.map { it.name } + t.checks.map { it.name } + t.exclusions.map { it.name } + t.triggers.filter { it.constraint }.map { it.name }

    private fun requireFreeConstraintName(t: Table, name: String) { if (name in constraintNames(t)) throw PgException("42710", "constraint \"$name\" for relation \"${t.name}\" already exists") }

    /** The name the server gives a constraint without one: [base], or [base] with a number while the table has a constraint of that name. */
    private fun freeConstraintName(t: Table, base: String): String {
        val taken = constraintNames(t).toSet() + t.reservedNames
        if (base !in taken) return base
        var i = 1
        while (base + i in taken) i++
        return base + i
    }

    /** A name for a key or index the server would give: [base], or [base] with a number added while a relation of the schema (or something of [table], still being built) has it. */
    private fun freeKeyName(schema: String, base: String, table: Table? = null): String {
        fun free(n: String) = !relationNameTaken(schema, n) && (table == null || (n != table.name && n !in table.reservedNames && table.constraints.none { it.name == n } && !table.plainIndexes.containsKey(n)))
        if (free(base)) return base
        var i = 1
        while (!free(base + i)) i++
        return base + i
    }

    private fun freeRelationName(schema: String, base: String, taken: List<String> = emptyList()): String {
        fun free(n: String) = n !in taken && db.table(schema, n) == null && db.view(schema, n) == null && db.sequence(schema, n) == null && db.allTables().none { t -> t.schema == schema && t.plainIndexes.containsKey(n) }
        if (free(base)) return base
        var i = 1
        while (!free(base + i)) i++
        return base + i
    }

    private fun makeColumn(c: S.ColumnDef, table: String, schema: String, analyzer: Analyzer, seqs: MutableList<Sequence>): Column {
        val collation = c.collation?.let { n -> Collations.canonical(n) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"$n\" for encoding \"UTF8\" does not exist") }
        val resolved = TypeSupport.resolve(c.type)
        val domain = resolved as? com.sunbeamforce.lethe.engine.types.DomainType
        val type = TypeSupport.unwrap(resolved)
        var default = c.default?.takeIf { !(it is Expr.Const && it.kind == Expr.Const.Kind.NULL) }     // DEFAULT NULL is no default; a domain's default is not copied here: Column.effectiveDefault looks it up when a row is made
        var notNull = c.notNull
        var identity: S.IdentityKind? = null
        if (TypeSupport.isSerial(c.type) || c.identity != null) {
            val seqName = freeRelationName(schema, "${table}_${c.name}_seq", seqs.map { it.name })
            val opts = (c.identity?.options ?: S.SequenceOptions()).let { if (it.dataType == null) it.copy(dataType = sequenceTypeOf(type)) else it }
            seqs += Sequence(seqName, opts)
            default = Expr.Call(QName(null, "nextval"), listOf(Expr.Const(Expr.Const.Kind.STRING, Library.quoteIdent(schema) + "." + Library.quoteIdent(seqName))))
            notNull = true
            identity = c.identity?.kind
        }
        if (default != null) {   // validates the default now; a sequence named in it must exist (the server looks it up when the table is created)
            analyzer.strictSequences = c.default != null && !(TypeSupport.isSerial(c.type) || c.identity != null)
            try { analyzer.coerce(analyzer.bind(default, Scope.EMPTY), type, assignment = true, what = "column \"${c.name}\"") } finally { analyzer.strictSequences = false }
        }
        return Column(c.name, type, notNull, default, identity, c.generated, domain, collation)
    }

    /** Adds a foreign key to [t]; the referenced table is [selfTable] for a self-reference, otherwise looked up. Existing rows must satisfy it. */
    private fun addForeignKey(t: Table, c: S.TableConstraint.ForeignKey, db: Database, selfTable: Table?) {
        val parent = if (c.refTable.name == t.name && (c.refTable.schema ?: t.schema) == t.schema) t else s.tableOf(c.refTable)
        if (parent.partitionKey != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "foreign keys referencing partitioned tables are not supported yet")
        var cols = c.columns.map { colIdx(t, it) }
        var refCols = if (c.refColumns.isEmpty()) (parent.constraints.firstOrNull { it.primary }?.columns ?: throw PgException("42830", "there is no primary key for referenced table \"${parent.name}\"")) else c.refColumns.map { n -> parent.columnIndex(n).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" referenced in foreign key constraint does not exist") } }
        if (cols.size != refCols.size) throw PgException("42830", "number of referencing and referenced columns for foreign key disagree")
        if (parent.constraints.none { it.columns == refCols }) {
            // the referenced columns may be listed in any order: a unique constraint over the same set of columns matches, and the pairs are put in that constraint's order
            val same = parent.constraints.firstOrNull { it.keyExprs == null && it.columns.size == refCols.size && refCols.toSet().size == refCols.size && it.columns.toSet() == refCols.toSet() }
                ?: throw PgException("42830", "there is no unique constraint matching given keys for referenced table \"${parent.name}\"")
            val order = same.columns.map { refCols.indexOf(it) }
            cols = order.map { cols[it] }; refCols = same.columns
        }
        checkPersistence(t, parent)
        parent.constraints.firstOrNull { it.columns == refCols }?.let { if (it.deferrable) throw PgException("55000", "cannot use a deferrable unique constraint for referenced table \"${parent.name}\"") }
        for ((i, ci) in cols.withIndex()) if (!fkCompatible(t.columns[ci].type, parent.columns[refCols[i]].type))
            throw PgException(SqlState.DATATYPE_MISMATCH, "foreign key constraint \"${c.name ?: nameOf(t, cols, "fkey")}\" cannot be implemented").withDetail("Key columns \"${t.columns[ci].name}\" and \"${parent.columns[refCols[i]].name}\" are of incompatible types: ${TypeSupport.display(t.columns[ci].type)} and ${TypeSupport.display(parent.columns[refCols[i]].type)}.")
        val fk = ForeignKey(c.name?.also { requireFreeConstraintName(t, it) } ?: freeConstraintName(t, nameOf(t, cols, "fkey")), t, cols, parent, refCols, FkAction.valueOf(c.onDelete.name), FkAction.valueOf(c.onUpdate.name), c.deferrable, c.initiallyDeferred)
        if (t !== selfTable || db.table(t.schema, t.name) != null) {
            // existing rows (ALTER TABLE ... ADD FOREIGN KEY) must already satisfy the constraint
            val snap = s.snapshot()
            for (v in t.data.scan().filter { it.visibleTo(snap) }) {
                val key = cols.map { v.values[it] }
                if (key.any { it == null }) continue
                val ok = parent.constraints.first { it.columns == refCols }.index[key.map { TypeSupport.key(it) }]?.any { s.dml.alive(it) } ?: false
                if (!ok) throw PgException(SqlState.FOREIGN_KEY_VIOLATION, "insert or update on table \"${t.name}\" violates foreign key constraint \"${fk.name}\"").withDetail("Key (${cols.joinToString(", ") { t.columns[it].name }})=(${key.joinToString(", ")}) is not present in table \"${parent.name}\".")
            }
        }
        t.foreignKeys += fk
    }

    // ---- DROP TABLE ---------------------------------------------------------------------------------------------------------------------

    // ---- triggers ------------------------------------------------------------------------------------------------------------------

    fun createTrigger(st: S.CreateTrigger): Result {
        val rel = s.relationOf(st.table)
        val t: Table? = rel as? Table
        val view: View? = rel as? View
        if (t == null && view == null) throw PgException("42809", "\"${rel.name}\" is not a table or view")
        if (t != null && t.partitionKey != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "triggers on partitioned tables are not supported yet").withDetail("Create the trigger on each partition.")
        if (t != null && st.timing == "INSTEAD") throw PgException("42809", "\"${t.name}\" is a table").withDetail("Tables cannot have INSTEAD OF triggers.")
        if (view != null && st.timing != "INSTEAD") throw PgException("42809", "\"${view.name}\" is a view").withDetail("Views cannot have ${if (st.forEachRow) "row" else "statement"}-level ${st.timing} triggers.")
        if (view != null && !st.forEachRow) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "INSTEAD OF triggers must be FOR EACH ROW")
        if ("TRUNCATE" in st.events) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "TRUNCATE triggers are not supported yet")
        val schemas = st.function.schema?.let { listOf(s.schemaFor(it)) } ?: s.relationPath()
        val named = schemas.flatMap { db.functionsNamed(it, st.function.name) }.filter { it.inputParams.isEmpty() }
        val fn = named.firstOrNull { it.returnKind == ReturnKind.TRIGGER }
            ?: if (named.isNotEmpty()) throw PgException("42P17", "function ${st.function.name} must return type trigger") else throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${st.function.name}() does not exist")
        if (s.enforce.active() && !s.grants.holds(s.enforce.role(), 'f', fn.owner.ifEmpty { "postgres" }, fn.acl, 'X')) s.enforce.denied("function", fn.name)
        val cols = st.updateColumns?.map { c -> rel.columns.indexOfFirst { it.name == c }.also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$c\" of relation \"${rel.name}\" does not exist") } }?.toSet()
        // a WHEN condition reads the old and the new row as OLD.col and NEW.col
        val whenBound = st.whenCondition?.let { w ->
            val scope = Scope(rel.columns.mapIndexed { i, c -> ScopeColumn("old", c.name, c.type, i) } + rel.columns.mapIndexed { i, c -> ScopeColumn("new", c.name, c.type, rel.columns.size + i) })
            Analyzer(s.session).let { an -> an.boolean(an.bind(w, scope)) }
        }
        val triggers = t?.triggers ?: view!!.triggers
        val from = st.fromTable?.let { s.tableOf(it) }
        val def = TriggerDef(st.name, rel, st.timing, st.events.toSet(), cols, st.forEachRow, whenBound, fn, st.args, st.constraint, st.deferrable, st.initiallyDeferred, from, st.whenCondition?.let { Deparse.expr(it) }?.takeIf { "..." !in it }, st.whenCondition)
        val existing = triggers.firstOrNull { it.name == st.name }
        if (existing != null) {
            if (!st.replace) throw PgException("42710", "trigger \"${st.name}\" for relation \"${rel.name}\" already exists")
            triggers.remove(existing)
        }
        triggers += def
        s.undo += { triggers.remove(def); existing?.let { triggers += it } }
        return Result.Command("CREATE TRIGGER")
    }

    fun dropTrigger(st: S.DropTrigger): Result {
        val rel = try { s.relationOf(st.table) } catch (e: PgException) { if (st.ifExists) return Result.Command("DROP TRIGGER") else throw e }
        val triggers = (rel as? Table)?.triggers ?: (rel as? View)?.triggers ?: throw PgException("42809", "\"${rel.name}\" is not a table or view")
        val d = triggers.firstOrNull { it.name == st.name }
        if (d == null) { if (st.ifExists) return Result.Command("DROP TRIGGER"); throw PgException(SqlState.UNDEFINED_OBJECT, "trigger \"${st.name}\" for table \"${rel.name}\" does not exist") }
        triggers.remove(d); s.undo += { triggers += d }
        return Result.Command("DROP TRIGGER")
    }

    private fun triggerState(t: Table, cmd: S.AlterCommand.TriggerState) {
        val targets = if (cmd.name == null) t.triggers.toList() else listOf(t.triggers.firstOrNull { it.name == cmd.name } ?: throw PgException(SqlState.UNDEFINED_OBJECT, "trigger \"${cmd.name}\" for table \"${t.name}\" does not exist"))
        val before = targets.map { it to it.enabled }
        targets.forEach { it.enabled = cmd.enabled }
        s.undo += { before.forEach { (d, e) -> d.enabled = e } }
    }

    // ---- row level security ---------------------------------------------------------------------------------------------------------

    private fun rowSecurityWords(kind: String) = when (kind) { "ENABLE" -> "ENABLE ROW SECURITY"; "DISABLE" -> "DISABLE ROW SECURITY"; "FORCE" -> "FORCE ROW SECURITY"; else -> "NO FORCE ROW SECURITY" }

    private fun rowSecurity(t: Table, kind: String) {
        if (t.foreignServer != null) {
            throw PgException("42809", "ALTER action ${rowSecurityWords(kind)} cannot be performed on relation \"${t.name}\"")
                .withDetail("This operation is not supported for foreign tables.")
        }
        val was = t.rowSecurity to t.forceRowSecurity
        when (kind) { "ENABLE" -> t.rowSecurity = true; "DISABLE" -> t.rowSecurity = false; "FORCE" -> t.forceRowSecurity = true; else -> t.forceRowSecurity = false }
        s.undo += { t.rowSecurity = was.first; t.forceRowSecurity = was.second }
    }

    private fun policyTable(name: QName): Table {
        val rel = s.relationOf(name)
        val table = rel as? Table
        if (table == null || table.foreignServer != null) throw PgException("42809", "\"${rel.name}\" is not a table")
        return table
    }

    /** The role names a policy is for: `$public` is everybody, `$current_user` and `$session_user` are replaced by the names they stand for now. */
    private fun policyRoles(roles: List<String>): List<String> = roles.map { r ->
        when (r) {
            "\$public" -> "public"
            "\$current_user" -> s.currentUserName()
            "\$session_user" -> s.sessionUserName()
            else -> { if (!(r == s.userName || r == "postgres" || s.db.roles.contains(r))) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$r\" does not exist"); r }
        }
    }.distinct().let { l -> if ("public" in l) listOf("public") else l }

    /** The expression is analysed as the server does when it makes the policy: types, columns, functions, subqueries. Returns the bound form and the relations it read. */
    internal fun analysePolicy(t: Table, e: Expr, what: String = "POLICY"): Pair<Bound, Set<Relation>> {
        val an = Analyzer(s.session)
        an.subqueryPlanner = { q, sc -> s.queries.planSelect(q, Analyzer(s.session), sc) }
        val deps = LinkedHashSet<Relation>()
        s.queries.dependencies = deps
        try {
            val b = an.bind(e, Queries.scopeOf(t, null))
            if (b.type !== Bool && b.type !== UnknownType) throw PgException(SqlState.DATATYPE_MISMATCH, "argument of $what must be type boolean, not type ${TypeSupport.display(b.type)}")
            return an.coerce(b, Bool) to deps
        } finally { s.queries.dependencies = null }
    }

    private fun policyShape(command: String, using: Expr?, check: Expr?) {
        if (command == "INSERT" && using != null) throw PgException(SqlState.SYNTAX_ERROR, "only WITH CHECK expression allowed for INSERT")
        if ((command == "SELECT" || command == "DELETE") && check != null) throw PgException(SqlState.SYNTAX_ERROR, "WITH CHECK cannot be applied to SELECT or DELETE")
    }

    private fun policyOf(t: Table, name: String): Policy = t.policies.firstOrNull { it.name == name } ?: throw PgException(SqlState.UNDEFINED_OBJECT, "policy \"$name\" for table \"${t.name}\" does not exist")

    /** Fills in a policy's expressions: analysed, their text made, and what they read recorded. */
    private fun policyExprs(t: Table, p: Policy, using: Expr?, check: Expr?) {
        val relations = LinkedHashSet<Relation>(); val calls = ArrayList<Pair<QName, Int>>(); val columns = HashSet<String>()
        fun one(e: Expr?): Pair<Expr?, String?> {
            if (e == null) return null to null
            val (bound, deps) = analysePolicy(t, e)
            relations += deps
            AstWalk.visit(e) { node, inSub ->
                when (node) {
                    is Expr.Call -> calls += node.name to node.args.size
                    is Expr.ColumnRef -> if (t.columnIndex(node.name) >= 0 && (node.qualifier == null && !inSub || node.qualifier == t.name)) columns += node.name
                    else -> {}
                }
            }
            return e to PolicyText.of(bound, e)
        }
        val (u, ut) = one(using); val (c, ct) = one(check)
        p.using = u; p.check = c; p.usingText = ut; p.checkText = ct
        p.relations = relations; p.calls = calls; p.columns = columns
    }

    fun createPolicy(st: S.CreatePolicy): Result {
        val t = policyTable(st.table)
        policyShape(st.command, st.using, st.withCheck)
        val roles = policyRoles(st.roles)
        if (t.policies.any { it.name == st.name }) throw PgException("42710", "policy \"${st.name}\" for table \"${t.name}\" already exists")
        val p = Policy(st.name, st.command, st.permissive, roles, null, null, null, null, emptySet(), emptyList(), emptySet())
        policyExprs(t, p, st.using, st.withCheck)
        t.policies += p
        s.undo += { t.policies.remove(p) }
        return Result.Command("CREATE POLICY")
    }

    fun alterPolicy(st: S.AlterPolicy): Result {
        val t = policyTable(st.table)
        val p = policyOf(t, st.name)
        policyShape(p.command, st.using, st.withCheck)
        val roles = st.roles?.let { policyRoles(it) }
        val before = Triple(p.roles, p.using to p.check, listOf(p.usingText, p.checkText)); val beforeDeps = Triple(p.relations, p.calls, p.columns)
        roles?.let { p.roles = it }
        if (st.using != null || st.withCheck != null) policyExprs(t, p, st.using ?: p.using, st.withCheck ?: p.check)
        s.undo += { p.roles = before.first; p.using = before.second.first; p.check = before.second.second; p.usingText = before.third[0]; p.checkText = before.third[1]; p.relations = beforeDeps.first; p.calls = beforeDeps.second; p.columns = beforeDeps.third }
        return Result.Command("ALTER POLICY")
    }

    fun dropPolicy(st: S.DropPolicy): Result {
        val rel = try { s.relationOf(st.table) } catch (e: PgException) { if (st.ifExists && e.sqlState == SqlState.UNDEFINED_TABLE) return Result.Command("DROP POLICY") else throw e }
        val t = rel as? Table ?: throw PgException("42809", "\"${rel.name}\" is not a table")
        val p = t.policies.firstOrNull { it.name == st.name } ?: if (st.ifExists) return Result.Command("DROP POLICY") else throw PgException(SqlState.UNDEFINED_OBJECT, "policy \"${st.name}\" for table \"${t.name}\" does not exist")
        t.policies.remove(p); s.undo += { t.policies += p }
        return Result.Command("DROP POLICY")
    }

    fun renamePolicy(st: S.RenamePolicy): Result {
        val t = policyTable(st.table)
        val p = policyOf(t, st.name)
        if (t.policies.any { it.name == st.to }) throw PgException("42710", "policy \"${st.to}\" for table \"${t.name}\" already exists")
        val old = p.name; p.name = st.to; s.undo += { p.name = old }
        return Result.Command("ALTER POLICY")
    }

    // ---- functions and procedures -----------------------------------------------------------------------------------------------------------

    /** The server's checks on a function's polymorphic and variadic declarations (42P13). */
    private fun checkPolymorphism(fn: UserFunction) {
        val ins = fn.inputParams
        ins.forEachIndexed { i, p -> if (p.mode == "VARIADIC") {
            if (i != ins.lastIndex) throw PgException("42P13", "VARIADIC parameter must be the last input parameter")
            if (p.type !is ArrayType && p.type !== PseudoTypes.AnyArray && p.type !== PseudoTypes.AnyCompatibleArray) throw PgException("42P13", "VARIADIC parameter must be an array")
        } }
        val result = listOfNotNull(fn.returnType) + fn.columns.map { it.second }
        val inputsPoly = ins.map { it.type }.filterIsInstance<PseudoType>()
        for (t in result.filterIsInstance<PseudoType>()) {
            val ok = inputsPoly.any { it.compatible == t.compatible }
            if (!ok) throw PgException("42P13", "cannot determine result data type").also { it.detail = "A result of type ${t.name} requires at least one input of type ${if (t.compatible) "anycompatible, anycompatiblearray, anycompatiblenonarray, anycompatiblerange, or anycompatiblemultirange" else "anyelement, anyarray, anynonarray, anyenum, anyrange, or anymultirange"}." }
        }
    }

    fun createFunction(st: S.CreateFunction): Result {
        val schema = s.createSchemaOf(st.name)
        if (st.language != "plpgsql" && st.language != "sql") throw PgException(if (st.language in setOf("c", "internal", "plpython3u", "plperl", "pltcl", "plv8", "java")) SqlState.FEATURE_NOT_SUPPORTED else SqlState.UNDEFINED_OBJECT, if (st.language in setOf("c", "internal", "plpython3u", "plperl", "pltcl", "plv8", "java")) "function language \"${st.language}\" is not supported" else "language \"${st.language}\" does not exist")
        val params = st.params.map { p -> FnParam(p.name, TypeSupport.unwrap(TypeSupport.resolve(p.type)), p.mode, p.default) }
        val tableCols = params.filter { it.mode == "TABLE" }; val outs = params.filter { it.mode == "OUT" || it.mode == "INOUT" }
        val kind: ReturnKind; val rtype: PgType?; val cols: List<Pair<String, PgType>>
        val returns = st.returns
        when {
            st.procedure -> { kind = ReturnKind.VOID; rtype = null; cols = emptyList() }
            returns == null -> { if (outs.size != 1) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "functions with several OUT parameters are not supported yet"); kind = ReturnKind.SCALAR; rtype = outs[0].type; cols = emptyList() }
            returns.name == "void" -> { kind = ReturnKind.VOID; rtype = null; cols = emptyList() }
            returns.name == "trigger" -> { kind = ReturnKind.TRIGGER; rtype = null; cols = emptyList() }
            tableCols.isNotEmpty() -> { kind = ReturnKind.SET_ROWS; rtype = null; cols = tableCols.map { (it.name ?: "column") to it.type } }
            else -> {
                val tbl = if (st.returnsSet) db.table(schema, returns.name.substringAfterLast('.')) else null
                if (returns.name == "record") throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "functions returning record are not supported yet")
                if (tbl != null) { kind = ReturnKind.SET_ROWS; rtype = null; cols = tbl.columns.map { it.name to it.type } }
                else { rtype = TypeSupport.unwrap(TypeSupport.resolve(percentType(returns) ?: returns)); kind = if (st.returnsSet) ReturnKind.SET_SCALAR else ReturnKind.SCALAR; cols = emptyList() }
            }
        }
        val fn = UserFunction(schema, st.name.name, params, kind, rtype, cols, st.language, st.body, st.strict, st.volatility, st.procedure, st.sqlBody)
        fn.securityDefiner = st.securityDefiner
        fn.config = st.config.map { c -> c.name.lowercase() to (c.value ?: if (c.fromCurrent) (s.settings[c.name.lowercase()] ?: "") else "") }
        checkPolymorphism(fn)
        val existing = db.functionsNamed(schema, st.name.name).firstOrNull { it.signature == fn.signature }
        fn.createdBy = s.topXid
        if (existing == null) { db.addFunction(fn); s.undo += { db.removeFunction(fn) } }
        else {
            if (!st.replace) throw PgException("42723", "function \"${st.name.name}\" already exists with same argument types")
            if (existing.returnKind != fn.returnKind || existing.returnType?.oid != fn.returnType?.oid) throw PgException("42P13", "cannot change return type of existing function")
            db.replaceFunction(existing, fn); s.undo += { db.replaceFunction(fn, existing) }
        }
        // the function exists while its body is checked, so a body may call the function itself; a failed check takes it out again
        if (!fn.polymorphic) try { s.checkFunctionBody(fn) } catch (e: PgException) { if (existing == null) db.removeFunction(fn) else db.replaceFunction(fn, existing); throw e }
        return Result.Command(if (st.procedure) "CREATE PROCEDURE" else "CREATE FUNCTION")
    }

    fun createAggregate(st: S.CreateAggregate): Result {
        val schema = s.createSchemaOf(st.name)
        val unknown = st.options.keys - setOf("sfunc", "stype", "initcond", "finalfunc")
        unknown.firstOrNull()?.let { throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "aggregate option \"$it\" is not supported yet") }
        val sfunc = st.options["sfunc"] ?: throw PgException("42P13", "aggregate sfunc must be specified")
        val stypeName = st.options["stype"] ?: throw PgException("42P13", "aggregate stype must be specified")
        val args = st.args.map { TypeSupport.unwrap(TypeSupport.resolve(it)) }
        val stype = TypeSupport.unwrap(TypeSupport.resolve(com.sunbeamforce.lethe.sql.TypeRef(stypeName.removeSuffix("[]"), isArray = stypeName.endsWith("[]"))))
        val agg = UserAggregate(schema, st.name.name, args, sfunc, stype, st.options["initcond"], st.options["finalfunc"])
        UserAggregates.check(s, agg)          // the functions must exist and fit
        val existing = db.aggregatesNamed(schema, st.name.name).firstOrNull { e -> e.argTypes.map { it.oid } == args.map { it.oid } }
        if (existing != null) {
            if (!st.replace) throw PgException("42723", "function \"${st.name.name}\"(${args.joinToString(", ") { TypeSupport.display(it) }}) already exists")
            db.removeAggregate(existing); s.undo += { db.addAggregate(existing) }
        }
        db.addAggregate(agg); s.undo += { db.removeAggregate(agg) }
        return Result.Command("CREATE AGGREGATE")
    }

    fun dropAggregate(st: S.DropAggregate): Result {
        for ((qn, types) in st.targets) {
            val schema = s.schemaOf(qn)
            val resolved = types.map { TypeSupport.unwrap(TypeSupport.resolve(it)) }
            val agg = db.aggregatesNamed(schema, qn.name).firstOrNull { e -> e.argTypes.map { it.oid } == resolved.map { it.oid } }
            if (agg == null) {
                if (st.ifExists) continue
                throw PgException(SqlState.UNDEFINED_FUNCTION, "aggregate ${qn.name}(${if (resolved.isEmpty()) "*" else resolved.joinToString(",") { TypeSupport.display(it) }}) does not exist")
            }
            db.removeAggregate(agg); s.undo += { db.addAggregate(agg) }
        }
        return Result.Command("DROP AGGREGATE")
    }

    fun dropFunction(st: S.DropFunction): Result {
        for ((qn, types) in st.targets) {
            val schema = s.schemaOf(qn)
            val cands = db.functionsNamed(schema, qn.name)
            val resolved = types?.map { TypeSupport.unwrap(TypeSupport.resolve(it)) }
            val matches = if (resolved == null) cands else cands.filter { fn -> fn.inputParams.map { it.type.oid } == resolved.map { it.oid } }
            if (matches.isEmpty()) {
                if (st.ifExists) continue
                throw PgException(SqlState.UNDEFINED_FUNCTION, "${if (st.procedure) "procedure" else "function"} ${qn.name}(${resolved?.joinToString(",") { TypeSupport.display(it) } ?: ""}) does not exist")
            }
            if (matches.size > 1) throw PgException("42725", "function name \"${qn.name}\" is not unique").also { it.hint = "Specify the argument list to select the function unambiguously." }
            val fn = matches[0]
            db.allCasts().firstOrNull { it.function === fn }?.let { c ->
                if (!st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop function ${fn.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }}) because other objects depend on it")
                    .withDetail("cast from ${TypeSupport.display(c.source)} to ${TypeSupport.display(c.target)} depends on function ${fn.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }})").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            }
            if (st.cascade) for (c in db.allCasts().filter { it.function === fn }) { db.removeCast(c); s.undo += { db.addCast(c) } }
            val ops = db.operatorsUsing(fn)
            if (ops.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop function ${fn.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }}) because other objects depend on it")
                .withDetail("operator ${ops.first().name}(${listOfNotNull(ops.first().left, ops.first().right).joinToString(",") { TypeSupport.display(it) }}) depends on function ${fn.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }})").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for (u in ops) { db.removeOperator(u); s.undo += { db.addOperator(u) } }
            if (st.cascade) {          // the triggers and policies that call it go too
                for (tb in db.allTables()) {
                    val trs = tb.triggers.filter { it.function === fn }; if (trs.isNotEmpty()) { tb.triggers.removeAll(trs); s.undo += { tb.triggers.addAll(trs) } }
                    val ps = tb.policies.filter { p -> p.calls.any { (cn, argc) -> cn.name == fn.name && argc == fn.inputParams.size } }; if (ps.isNotEmpty()) { tb.policies.removeAll(ps); s.undo += { tb.policies.addAll(ps) } }
                }
            }
            db.allTables().firstNotNullOfOrNull { tb -> tb.triggers.firstOrNull { it.function === fn } }?.let { tr ->
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop function ${fn.name} because other objects depend on it").withDetail("trigger ${tr.name} on table ${tr.table.name} depends on function ${fn.name}()").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            }
            db.allTables().firstNotNullOfOrNull { tb -> tb.policies.firstOrNull { p -> p.calls.any { (cn, argc) -> cn.name == fn.name && argc == fn.inputParams.size } }?.let { tb to it } }?.let { (tb, p) ->
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop function ${fn.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }}) because other objects depend on it").withDetail("policy ${p.name} on table ${tb.name} depends on function ${fn.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }})")
            }
            db.removeFunction(fn); s.undo += { db.addFunction(fn) }
        }
        return Result.Command(if (st.procedure) "DROP PROCEDURE" else "DROP FUNCTION")
    }

    // ---- enum types ---------------------------------------------------------------------------------------------------------------

    fun createEnum(st: S.CreateEnum): Result {
        val schema = s.createSchemaOf(st.name)
        if (db.enumTypeIn(schema, st.name.name) != null || db.table(schema, st.name.name) != null || db.view(schema, st.name.name) != null) throw PgException("42710", "type \"${st.name.name}\" already exists")
        st.labels.groupBy { it }.filter { it.value.size > 1 }.keys.firstOrNull()?.let { dup ->
            if (s.engine.version.major >= 19) throw PgException("42710", "enum label \"$dup\" used more than once")          // 19 checks the list itself, earlier majors fail on the catalog's unique index
            throw PgException(SqlState.UNIQUE_VIOLATION, "duplicate key value violates unique constraint \"pg_enum_typid_label_index\"") }      // checked against Postgres
        st.labels.firstOrNull { it.toByteArray().size > 63 }?.let { throw PgException("42602", "invalid enum label \"$it\"").withDetail("Labels must be 63 bytes or less.") }
        val type = com.sunbeamforce.lethe.engine.types.EnumType(db.allocateOid(), db.allocateOid(), schema, st.name.name, st.labels)
        type.createdBy = s.topXid
        db.addEnum(type); s.undo += { db.dropEnum(type) }
        return Result.Command("CREATE TYPE")
    }

    fun createRange(st: S.CreateRange): Result {
        val schema = s.createSchemaOf(st.name)
        if (db.enumTypeIn(schema, st.name.name) != null || db.compositeIn(schema, st.name.name) != null || db.customRangeIn(schema, st.name.name) != null || db.table(schema, st.name.name) != null)
            throw PgException("42710", "type \"${st.name.name}\" already exists")
        val subtype = st.subtype?.let { TypeSupport.resolve(it) } ?: throw PgException(SqlState.SYNTAX_ERROR, "type attribute \"subtype\" is required")
        val base = st.name.name
        val mrName = if (base.endsWith("range")) base.removeSuffix("range") + "multirange" else base + "_multirange"
        val rt = RangeType(db.allocateOid(), base, db.allocateOid(), TypeSupport.unwrap(subtype), discreteOverride = false)
        val mt = MultiRangeType(db.allocateOid(), mrName, db.allocateOid(), rt)
        rt.schema = schema; mt.schema = schema; rt.createdBy = s.topXid; mt.createdBy = s.topXid
        db.addRange(rt); s.undo += { db.dropRange(rt) }
        return Result.Command("CREATE TYPE")
    }

    fun createComposite(st: S.CreateComposite): Result {
        val schema = s.createSchemaOf(st.name)
        if (db.enumTypeIn(schema, st.name.name) != null || db.compositeIn(schema, st.name.name) != null || db.table(schema, st.name.name) != null || db.view(schema, st.name.name) != null) throw PgException("42710", "type \"${st.name.name}\" already exists")
        st.fields.groupBy { it.first }.filter { it.value.size > 1 }.keys.firstOrNull()?.let { throw PgException("42701", "column \"$it\" specified more than once") }
        val type = com.sunbeamforce.lethe.engine.types.RecordType(st.fields.map { (n, t) -> n to TypeSupport.resolve(t) }, st.name.name)
        type.schema = schema; type.createdBy = s.topXid
        db.addComposite(type); s.undo += { db.dropComposite(type) }
        return Result.Command("CREATE TYPE")
    }

    fun alterEnum(st: S.AlterEnum): Result {
        val schema = s.schemaOf(st.name)
        val type = db.enumTypeIn(schema, st.name.name) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${st.name.name}\" does not exist")
        if (st.renameFrom != null) {
            if (!type.has(st.renameFrom!!)) throw PgException("22023", "\"${st.renameFrom}\" is not an existing enum label")
            if (type.has(st.label)) throw PgException("42710", "enum label \"${st.label}\" already exists")
            type.rename(st.renameFrom!!, st.label); s.undo += { type.rename(st.label, st.renameFrom!!) }
            return Result.Command("ALTER TYPE")
        }
        if (type.has(st.label)) {
            if (st.ifNotExists) return Result.Command("ALTER TYPE")
            throw PgException("42710", "enum label \"${st.label}\" already exists")
        }
        if (st.label.toByteArray().size > 63) throw PgException("42602", "invalid enum label \"${st.label}\"")
        type.add(st.label, st.neighbor, st.after)
        s.undo += { type.remove(st.label) }
        return Result.Command("ALTER TYPE")
    }

    private fun usesType(c: PgType, t: PgType): Boolean = c === t || (c is ArrayType && usesType(c.element, t))

    fun dropType(st: S.DropType): Result {
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val range = db.customRangeIn(schema, n.name)
            if (range != null) {
                val user = db.allTables().firstOrNull { tb -> tb.columns.any { it.type === range || it.type === range.multirange } }?.let { tb -> "column ${tb.columns.first { it.type === range || it.type === range.multirange }.name} of table ${tb.name}" }
                if (user != null) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop type ${n.name} because other objects depend on it").withDetail("$user depends on type ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
                db.dropRange(range); s.undo += { db.addRange(range) }
                continue
            }
            val type = db.enumTypeIn(schema, n.name) ?: db.compositeIn(schema, n.name)
            if (type == null) { if (st.ifExists) continue; throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${n.name}\" does not exist") }
            val user = db.allTables().firstOrNull { tb -> tb.columns.any { usesType(it.type, type) } }?.let { tb -> "column ${tb.columns.first { usesType(it.type, type) }.name} of table ${tb.name}" }
                ?: db.allViews().firstOrNull { v -> v.columns.any { usesType(it.type, type) } }?.let { v -> "column ${v.columns.first { usesType(it.type, type) }.name} of view ${v.name}" }
            val castUsers = db.allCasts().filter { it.source.oid == type.oid || it.target.oid == type.oid }
            if (user == null && castUsers.isNotEmpty()) {
                if (!st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop type ${n.name} because other objects depend on it")
                    .withDetail("cast from ${TypeSupport.display(castUsers.first().source)} to ${TypeSupport.display(castUsers.first().target)} depends on type ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
                for (c in castUsers) { db.removeCast(c); s.undo += { db.addCast(c) } }
            }
            if (user != null && st.cascade && db.allViews().none { v -> v.columns.any { usesType(it.type, type) } }) {          // CASCADE drops the columns of that type (and the casts)
                for (c in castUsers) { db.removeCast(c); s.undo += { db.addCast(c) } }
                for (tb in db.allTables()) for (c in tb.columns.filter { usesType(it.type, type) }.map { it.name }) dropColumn(tb, S.AlterCommand.DropColumn(c, false, true))
            } else if (user != null) {
                if (st.cascade) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "DROP TYPE ... CASCADE is not supported yet")
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop type ${n.name} because other objects depend on it").withDetail("$user depends on type ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            }
            if (type is com.sunbeamforce.lethe.engine.types.RecordType) { db.dropComposite(type); s.undo += { db.addComposite(type) } } else { type as com.sunbeamforce.lethe.engine.types.EnumType; db.dropEnum(type); s.undo += { db.addEnum(type) } }
        }
        return Result.Command("DROP TYPE")
    }

    // ---- views ----------------------------------------------------------------------------------------------------------------------

    fun createView(st: S.CreateView): Result {
        val schema0 = s.createSchemaOf(st.name, st.persistence)
        var schema = schema0
        val old = db.view(schema, st.name.name)
        if (db.table(schema, st.name.name) != null) throw PgException(if (st.replace) "42809" else SqlState.DUPLICATE_TABLE, if (st.replace) "\"${st.name.name}\" is not a view" else "relation \"${st.name.name}\" already exists")
        if (db.sequence(schema, st.name.name) != null || (old != null && !st.replace)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.name.name}\" already exists")
        val deps = LinkedHashSet<Relation>()
        val bindings = LinkedHashMap<Pair<String?, String>, Relation>()
        s.queries.dependencies = deps; s.queries.bindingRecorder = bindings
        val plan = try { s.queries.planSelect(st.query, Analyzer(s.session), null) } finally { s.queries.dependencies = null; s.queries.bindingRecorder = null }
        if (st.columnNames.size > plan.columns.size) throw PgException(SqlState.SYNTAX_ERROR, "CREATE VIEW specifies more column names than columns")
        val cols = plan.columns.mapIndexed { i, ci -> Column(st.columnNames.getOrNull(i) ?: ci.name, if (ci.type === UnknownType) Text else ci.type, false, null, collation = ci.collation) }          // a view column keeps the collation of the column it shows
        cols.groupBy { it.name }.filter { it.value.size > 1 }.keys.firstOrNull()?.let { throw PgException(SqlState.DUPLICATE_COLUMN, "column \"$it\" specified more than once") }
        // a view over a temporary relation is itself temporary (the server says so in a notice); one named in a permanent schema is refused
        if (!isTempSchema(schema) && deps.any { isTempSchema(it.schema) }) {
            if (st.name.schema != null) throw PgException("42P16", "cannot create temporary relation in non-temporary schema")
            schema = s.ensureTempSchema()
            if (db.view(schema, st.name.name) != null || db.table(schema, st.name.name) != null || db.sequence(schema, st.name.name) != null) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.name.name}\" already exists")
        }
        val view = View(schema, st.name.name, cols, st.query, deps, st.checkOption).also { it.bindings = bindings }
        view.createdBy = s.topXid
        view.securityInvoker = st.securityInvoker
        if (old == null) { db.addView(view); s.undo += { db.dropView(view) } }
        else {
            // OR REPLACE may add columns at the end but not rename, retype or remove any
            if (cols.size < old.columns.size) throw PgException("42P16", "cannot drop columns from view")
            old.columns.forEachIndexed { i, c ->
                if (cols[i].name != c.name) throw PgException("42P16", "cannot change name of view column \"${c.name}\" to \"${cols[i].name}\"")
                if (cols[i].type !== c.type && cols[i].type.oid != c.type.oid) throw PgException("42P16", "cannot change data type of view column \"${c.name}\" from ${TypeSupport.display(c.type)} to ${TypeSupport.display(cols[i].type)}")
            }
            view.owner = old.owner          // OR REPLACE keeps the owner
            db.replaceView(old, view); s.undo += { db.replaceView(view, old) }
        }
        return Result.Command(if (st.replace) "CREATE VIEW" else "CREATE VIEW")
    }

    /** [v] and, transitively, every view that reads it. */
    private fun withDependentViews(v: View): List<View> {
        val out = LinkedHashSet<View>(); val todo = ArrayDeque(listOf(v))
        while (todo.isNotEmpty()) { val x = todo.removeFirst(); if (out.add(x)) todo.addAll(db.viewsReading(x)) }
        return out.toList().asReversed()          // dependents first
    }

    fun dropView(st: S.DropView): Result {
        // every name is looked up first, as the server does; views that read one another may be named together
        val targets = ArrayList<View>()
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val v = db.view(schema, n.name)
            if (v == null) {
                if (db.table(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a view").also { it.hint = "Use DROP TABLE to remove a table." }
                if (st.ifExists) continue
                throw PgException(SqlState.UNDEFINED_TABLE, "view \"${n.name}\" does not exist")
            }
            targets += v
        }
        val named = targets.toSet()
        for (v in targets) {
            if (db.view(v.schema, v.name) !== v) continue                    // already dropped with an earlier one
            val all = withDependentViews(v)
            val blocking = all.filter { it !in named }
            if (blocking.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop view ${v.name} because other objects depend on it").withDetail("view ${blocking.first().name} depends on view ${v.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for (x in all) if (db.view(x.schema, x.name) === x) { db.dropView(x); s.undo += { db.addView(x) } }
        }
        return Result.Command("DROP VIEW")
    }

    /** After a column was dropped or retyped: every view still has to plan and keep its column types, or the change is refused as Postgres refuses it. */
    private fun ensureViewsStillWork(t: Table, what: String, cascade: Boolean = false) {
        for (v in db.viewsReading(t) + db.viewsReading(t).flatMap { withDependentViews(it) }.distinct()) {
            if (cascade && db.view(v.schema, v.name) == null) continue          // already dropped with an earlier view
            val plan = try { s.queries.planBound(v.query, v.bindings, Analyzer(s.session), v.columnAliases) } catch (e: PgException) { null }
            val ok = plan != null && plan.columns.size >= v.columns.size && v.columns.indices.all { i -> (plan.columns[i].type === v.columns[i].type || plan.columns[i].type.oid == v.columns[i].type.oid) }
            if (!ok && cascade) { for (x in withDependentViews(v)) if (db.view(x.schema, x.name) != null) { db.dropView(x); s.undo += { db.addView(x) } }; continue }
            if (!ok && what.startsWith("alter type")) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot alter type of a column used by a view or rule").withDetail("view ${v.name} depends on table ${t.name}")
            if (!ok) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot $what of table ${t.name} because other objects depend on it").withDetail("view ${v.name} depends on table ${t.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
        }
    }

    /** Whether a table, view, sequence or index of this schema already has the name (they share one namespace). */
    internal fun relationNameTaken(schema: String, name: String): Boolean = db.table(schema, name) != null || db.view(schema, name) != null || db.sequence(schema, name) != null || indexExists(schema, name)

    private fun refuseWhileViewsRead(t: Table, what: String) {
        db.viewsReading(t).firstOrNull()?.let { throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what of ${t.name} is not supported yet while view ${it.name} reads it") }
    }

    private fun descendants(t: Table): List<Table> = t.partitions.flatMap { listOf(it.table) + descendants(it.table) }

    fun dropTable(st: S.DropTable): Result {
        // the kind of every named relation is checked before anything is dropped (a view or sequence in the list is an error even when earlier names drop fine)
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val found = db.table(schema, n.name)
            if (found != null) {
                val isForeign = found.foreignServer != null
                if (isForeign && !st.foreign) {
                    throw PgException("42809", "\"${n.name}\" is not a table").also { it.hint = "Use DROP FOREIGN TABLE to remove a foreign table." }
                }
                if (!isForeign && st.foreign) {
                    throw PgException("42809", "\"${n.name}\" is not a foreign table").also { it.hint = "Use DROP TABLE to remove a table." }
                }
                continue
            }
            if (db.view(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a table").also { it.hint = "Use DROP VIEW to remove a view." }
            if (db.sequence(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a table").also { it.hint = "Use DROP SEQUENCE to remove a sequence." }
        }
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val t = db.table(schema, n.name)
            if (t == null) {
                if (db.view(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a table").also { it.hint = "Use DROP VIEW to remove a view." }
                if (db.sequence(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a table").also { it.hint = "Use DROP SEQUENCE to remove a sequence." }
                val noun = if (st.foreign) "foreign table" else "table"
                if (st.ifExists) { s.notices += PgNotice("NOTICE", "00000", "$noun \"${n.name}\" does not exist, skipping"); continue }
                throw PgException(if (st.foreign) SqlState.UNDEFINED_OBJECT else SqlState.UNDEFINED_TABLE, "$noun \"${n.name}\" does not exist")
            }
            if (t.matviewQuery != null) throw PgException("42809", "\"${n.name}\" is not a table").also { it.hint = "Use DROP MATERIALIZED VIEW to remove a materialized view." }
            val policyReaders = db.allTables().filter { o -> o !== t && o.policies.any { t in it.relations } }
            if (policyReaders.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop table ${n.name} because other objects depend on it")
                .withDetail("policy ${policyReaders.first().policies.first { p -> t in p.relations }.name} on table ${policyReaders.first().name} depends on table ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for (o in policyReaders) { val gone = o.policies.filter { p -> t in p.relations }; o.policies.removeAll(gone); s.undo += { o.policies.addAll(gone) } }
            val matReaders = db.allTables().filter { t in it.matviewDeps }
            if (matReaders.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop table ${n.name} because other objects depend on it").withDetail("materialized view ${matReaders.first().name} depends on table ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for (m in matReaders) { db.dropTable(m); s.undo += { db.addTable(m) } }
            val dependents = db.allTables().filter { it !== t }.flatMap { o -> o.foreignKeys.filter { it.refTable === t }.map { o to it } }
            if (dependents.isNotEmpty() && !st.cascade) {
                val (o, fk) = dependents.first()
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop table ${n.name} because other objects depend on it").withDetail("constraint ${fk.name} on table ${o.name} depends on table ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            }
            val readers = db.viewsReading(t).flatMap { withDependentViews(it) }.distinct()
            if (readers.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop table ${n.name} because other objects depend on it").withDetail("view ${readers.first().name} depends on table ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for (v in readers) { db.dropView(v); s.undo += { db.addView(v) } }
            for ((o, fk) in dependents) { o.foreignKeys.remove(fk); s.undo += { o.foreignKeys += fk } }
            inheritance.requireNoChildren(t, st.cascade)
            val inherited = t.inheritanceTree().drop(1)          // CASCADE drops the tables that inherit from it
            val relink = inheritance.unlink(listOf(t) + inherited)
            val below = t.partitions.flatMap { it.table.let { c -> listOf(c) + descendants(c) } } + inherited          // dropping a partitioned table drops its partitions
            val link = t.partitionParent?.partitions?.firstOrNull { it.table === t }
            link?.let { t.partitionParent!!.partitions.remove(it) }
            for (d in below) { s.publications.forget(d); db.dropTable(d); d.ownedSequences.forEach { x -> db.dropSequence(d.schema, x.name) } }
            s.statistics.dropFor(t)
            s.publications.forget(t)
            db.dropTable(t); t.ownedSequences.forEach { db.dropSequence(schema, it.name) }
            s.undo += {
                relink()
                db.addTable(t)
                t.ownedSequences.forEach { db.addSequence(schema, it) }
                for (d in below) { db.addTable(d); d.ownedSequences.forEach { x -> db.addSequence(d.schema, x) } }
                link?.let { t.partitionParent?.partitions?.add(it) }
            }
        }
        return Result.Command("DROP TABLE")
    }

    // ---- sequences ----------------------------------------------------------------------------------------------------------------------

    fun createSequence(st: S.CreateSequence): Result {
        val schema = s.createSchemaOf(st.name, st.persistence)
        if (db.sequence(schema, st.name.name) != null || db.table(schema, st.name.name) != null) {
            if (st.ifNotExists) return Result.Command("CREATE SEQUENCE")
            throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.name.name}\" already exists")
        }
        val seq = Sequence(st.name.name, st.options)
        seq.createdBy = s.topXid
        db.addSequence(schema, seq)
        s.undo += { db.dropSequence(schema, seq.name) }
        st.options.ownedBy?.let { ownedBy(seq, it) }
        return Result.Command("CREATE SEQUENCE")
    }

    /** `ALTER TABLE|VIEW|MATERIALIZED VIEW ... RENAME TO`: a table (or materialized view) goes through the table path, a view or a sequence is renamed here. */
    fun renameAny(st: S.RenameAny): Result {
        val tag = "ALTER ${st.kind}"
        val schema = s.schemaOf(st.name)
        val t = db.table(schema, st.name.name); val v = db.view(schema, st.name.name); val q = db.sequence(schema, st.name.name)
        if (t == null && v == null && q == null) { if (st.ifExists) return Result.Command(tag); throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${st.name}\" does not exist") }
        when (st.kind) {
            "VIEW" -> if (v == null) throw PgException("42809", "\"${st.name.name}\" is not a view")
            "MATERIALIZED VIEW" -> if (t?.matviewQuery == null) throw PgException("42809", "\"${st.name.name}\" is not a materialized view")
        }
        if (t != null) return alterTable(S.AlterTable(st.name, listOf(S.AlterCommand.RenameTable(st.to)), st.ifExists)).let { Result.Command(tag) }
        if (relationNameTaken(schema, st.to)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.to}\" already exists")
        if (v != null) { val old = v.name; db.renameView(v, st.to); s.undo += { db.renameView(v, old) } }
        else if (q != null) { val old = q.name; db.renameSequence(schema, q, st.to); s.undo += { db.renameSequence(schema, q, old) } }
        return Result.Command(tag)
    }

    fun renameRelation(st: S.RenameRelation): Result {
        val schema = s.schemaOf(st.name)
        if (st.sequence) {
            val seq = db.sequence(schema, st.name.name) ?: if (st.ifExists) return Result.Command("ALTER SEQUENCE") else throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${st.name}\" does not exist")
            if (indexExists(schema, st.to)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.to}\" already exists")
            val old = seq.name; db.renameSequence(schema, seq, st.to); s.undo += { db.renameSequence(schema, seq, old) }
            return Result.Command("ALTER SEQUENCE")
        }
        val owner = db.allTables().firstOrNull { t -> t.schema == schema && (t.constraints.any { it.name == st.name.name } || t.plainIndexes.containsKey(st.name.name)) }
            ?: if (st.ifExists) return Result.Command("ALTER INDEX") else throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${st.name}\" does not exist")
        if (indexExists(schema, st.to)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.to}\" already exists")
        val c = owner.constraints.firstOrNull { it.name == st.name.name }
        if (owner.replicaIndex == st.name.name) {
            owner.replicaIndex = st.to
            s.undo += { owner.replicaIndex = st.name.name }
        }
        if (c != null) { val old = c.name; c.name = st.to; s.undo += { c.name = old } }
        else { val cols = owner.plainIndexes.remove(st.name.name)!!; val data = owner.plainData.remove(st.name.name); owner.plainIndexes[st.to] = cols; if (data != null) owner.plainData[st.to] = data; s.undo += { owner.plainIndexes.remove(st.to); owner.plainData.remove(st.to); owner.plainIndexes[st.name.name] = cols; if (data != null) owner.plainData[st.name.name] = data } }
        return Result.Command("ALTER INDEX")
    }

    fun alterSequence(st: S.AlterSequence): Result {
        val schema = s.schemaOf(st.name)
        val seq = db.sequence(schema, st.name.name) ?: if (st.ifExists) return Result.Command("ALTER SEQUENCE") else throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${st.name}\" does not exist")
        val before = seq.alter(st.options)
        s.undo += { seq.restore(before) }
        if (st.restart) seq.restart(st.restartWith)
        st.options.ownedBy?.let { ownedBy(seq, it) }
        return Result.Command("ALTER SEQUENCE")
    }

    /** `OWNED BY table.column` ties the sequence's life to the table (dropped with it); `OWNED BY NONE` (an empty list) detaches it. */
    private fun ownedBy(seq: Sequence, target: List<String>) {
        val previous = db.allTables().filter { seq in it.ownedSequences }
        if (target.isEmpty()) { previous.forEach { it.ownedSequences.remove(seq) }; s.undo += { previous.forEach { it.ownedSequences += seq } }; return }
        if (target.size < 2) throw PgException(SqlState.SYNTAX_ERROR, "invalid OWNED BY option").also { it.hint = "Specify OWNED BY table.column or OWNED BY NONE." }
        val t = s.tableOf(QName(if (target.size == 3) target[0] else null, target[target.size - 2]))
        if (t.columnIndex(target.last()) < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${target.last()}\" of relation \"${t.name}\" does not exist")
        previous.forEach { it.ownedSequences.remove(seq) }
        if (seq !in t.ownedSequences) t.ownedSequences += seq
        s.undo += { t.ownedSequences.remove(seq); previous.forEach { it.ownedSequences += seq } }
    }

    fun dropSequence(st: S.DropSequence): Result {
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val seq = db.sequence(schema, n.name)
            if (seq == null) { if (st.ifExists) continue; throw PgException(SqlState.UNDEFINED_TABLE, "sequence \"${n.name}\" does not exist") }
            db.allTables().firstOrNull { t -> t.ownedSequences.contains(seq) }?.takeIf { !st.cascade }?.let { t ->
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop sequence ${n.name} because other objects depend on it").withDetail("default value for column of table ${t.name} depends on sequence ${n.name}")
            }
            // a column default that calls nextval on it depends on it: refused, or with CASCADE the default is dropped
            val users = db.allTables().flatMap { t -> t.columns.withIndex().filter { (_, c) -> defaultUses(c.default, schema, n.name, t.schema) }.map { (i, c) -> Triple(t, i, c) } }
            if (users.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop sequence ${n.name} because other objects depend on it")
                .withDetail("default value for column ${users.first().third.name} of table ${users.first().first.name} depends on sequence ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for ((t, i, _) in users) { val before = t.columns; t.columns = t.columns.mapIndexed { j, c -> if (j == i) c.copy(default = null) else c }; s.undo += { t.columns = before } }
            val owners = db.allTables().filter { it.ownedSequences.contains(seq) }
            owners.forEach { o -> o.ownedSequences.remove(seq); s.undo += { o.ownedSequences += seq } }
            db.dropSequence(schema, n.name)
            s.undo += { db.addSequence(schema, seq) }
        }
        return Result.Command("DROP SEQUENCE")
    }

    /** Does a column default call nextval on the sequence [name] of [schema] (the default's constant names it, qualified or not; [tableSchema] is where an unqualified name was looked up)? */
    private fun defaultUses(default: Expr?, schema: String, name: String, tableSchema: String): Boolean {
        val call = default as? Expr.Call ?: return false
        if (call.name.name != "nextval") return false
        val parts = QualifiedNames.parse((call.args.firstOrNull() as? Expr.Const)?.text ?: return false)
        return parts.last() == name && (parts.size < 2 || parts[parts.size - 2] == schema) && (parts.size >= 2 || tableSchema == schema || schema == "public")
    }

    // ---- indexes ------------------------------------------------------------------------------------------------------------------------

    private fun indexExists(schema: String, name: String) = db.allTables().any { t -> t.schema == schema && (t.name == name || t.constraints.any { it.name == name } || t.plainIndexes.containsKey(name)) } || db.sequence(schema, name) != null

    private fun deparse(e: Expr): String = when (e) {
        is Expr.ColumnRef -> e.name
        is Expr.Call -> "${e.name.name}(${e.args.joinToString(", ") { deparse(it) }})"
        is Expr.Const -> e.text ?: "NULL"
        is Expr.Cast -> "${deparse(e.arg)}::${e.type.name}"
        is Expr.Binary -> "${deparse(e.left)} ${e.op} ${deparse(e.right)}"
        else -> "expr"
    }

    fun createIndex(st: S.CreateIndex): Result = createIndex0(st).also { noteIndexBuilt(s.tableOf(st.table)) }

    /** Building an index leaves the table's page and row counts in `pg_class`, as the server's index build does. */
    fun noteIndexBuilt(t: Table) {
        val snap = s.snapshot()
        val live = t.data.scan().count { it.visibleTo(snap) }.toFloat()
        if (s.engine.version.major < 18) { t.relPages = t.data.layout.pageCount; t.relTuples = live }          // 18 no longer touches the table's own counts when an index is built
        // an index built just now records its own size and row count
        val planner = Planner(s)
        for (n in t.indexNames()) if (n !in t.indexRel) t.indexRel[n] = planner.indexPages(t, n) to live
    }

    private fun createIndex0(st: S.CreateIndex): Result {
        val t = s.tableOf(st.table)
        if (t.foreignServer != null) s.foreignTables.refuse(t, "create index on")
        val populated = run { val snap = s.snapshot(); t.data.scan().any { it.visibleTo(snap) } }
        val plain = st.keys.all { it.column != null } && st.where == null
        val cols = if (plain) st.keys.map { k -> t.columnIndex(k.column!!).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${k.column}\" does not exist") } } else emptyList()
        val name = st.name ?: if (plain) freeKeyName(t.schema, nameOf(t, cols, "idx"), t) else "${t.name}_${st.keys.joinToString("_") { it.column ?: (it.expr as? Expr.Call)?.name?.name ?: "expr" }}_idx"
        if (indexExists(t.schema, name)) { if (st.ifNotExists) return Result.Command("CREATE INDEX"); throw PgException(SqlState.DUPLICATE_TABLE, "relation \"$name\" already exists") }
        val keyExprs = st.keys.map { it.expr ?: Expr.ColumnRef(null, it.column!!) }
        // every name used must exist, even in expressions and the predicate
        val an = Analyzer(s.session); val scope = Queries.scopeOf(t, null)
        keyExprs.forEach { an.bind(it, scope) }; st.where?.let { an.boolean(an.bind(it, scope)) }
        if (st.unique) addUnique(t, if (plain) UniqueConstraint(name, cols, false, isIndex = true) else UniqueConstraint(name, emptyList(), false, isIndex = true, keyExprs = keyExprs, where = st.where), keyNames = st.keys.map { it.column ?: deparse(it.expr!!) })
        else { t.plainIndexes[name] = cols; if (!plain) t.plainDefs[name] = keyExprs to st.where; t.rebuildPlainIndex(name); s.undo += { t.plainIndexes.remove(name); t.plainData.remove(name); t.plainDefs.remove(name) } }
        if (populated) t.bulkBuilt += name
        for (p in t.partitions) createIndex(st.copy(name = null, table = com.sunbeamforce.lethe.sql.QName(p.table.schema, p.table.name)))          // an index on a partitioned table exists on every partition
        return Result.Command("CREATE INDEX")
    }

    /** Registers [c] on [t], building its index from the live rows; duplicates among them fail like Postgres's `could not create unique index`. */
    private fun addUnique(t: Table, c: UniqueConstraint, keyNames: List<String>? = null) {
        if (relationNameTaken(t.schema, c.name) || c.name == t.name) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${c.name}\" already exists")          // a key owns an index, and indexes share the namespace of relations
        requireFreeConstraintName(t, c.name)
        requireKey(t, c)
        val snap = s.snapshot(); val ctx = EvalContext(emptyArray(), s)
        val seen = HashMap<List<Any?>, RowVersion>()
        for (v in t.data.scan().filter { it.visibleTo(snap) }) {
            val key = s.dml.uniqueKey(t, c, v.values, ctx) ?: continue
            val k = key
            if (seen.put(k, v) != null) throw PgException(SqlState.UNIQUE_VIOLATION, "could not create unique index \"${c.name}\"").withDetail("Key (${(keyNames ?: c.columns.map { t.columns[it].name }).joinToString(", ")})=(${key.joinToString(", ") { it.toString() }}) is duplicated.")
            c.index.computeIfAbsent(k) { ArrayList() }.add(v)
        }
        t.constraints += c
        s.undo += { t.constraints.remove(c) }
    }

    fun dropIndex(st: S.DropIndex): Result {
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val owner = db.allTables().firstOrNull { t -> t.schema == schema && (t.constraints.any { it.name == n.name } || t.plainIndexes.containsKey(n.name)) }
            if (owner == null) { if (st.ifExists) continue; throw PgException(SqlState.UNDEFINED_TABLE, "index \"${n.name}\" does not exist") }
            val c = owner.constraints.firstOrNull { it.name == n.name }
            if (c != null) {
                if (!c.isIndex) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop index ${n.name} because constraint ${n.name} on table ${owner.name} requires it").also { it.hint = "You can drop constraint ${n.name} on table ${owner.name} instead." }
                if (owner.foreignKeys.isEmpty() && db.allTables().any { o -> o.foreignKeys.any { it.refTable === owner && it.refColumns == c.columns } && owner.constraints.count { it.columns == c.columns } == 1 })
                    throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop index ${n.name} because other objects depend on it")
                owner.constraints.remove(c); s.undo += { owner.constraints += c }
            } else { val cols = owner.plainIndexes.remove(n.name)!!; val data = owner.plainData.remove(n.name); s.undo += { owner.plainIndexes[n.name] = cols; if (data != null) owner.plainData[n.name] = data } }
        }
        return Result.Command("DROP INDEX")
    }

    // ---- TRUNCATE -----------------------------------------------------------------------------------------------------------------------

    fun truncate(st: S.Truncate): Result {
        // truncating a partitioned table truncates its partitions, and a table the tables that inherit from it (not with ONLY)
        val tables = st.tables.withIndex().flatMap { (i, name) ->
            val leaves = s.tableOf(name).leaves()
            if (i in st.only) leaves else leaves.flatMap { it.inheritanceTree() }
        }.distinct()
        tables.firstOrNull { it.foreignServer != null }?.let { s.foreignTables.noHandler(it) }
        for (t in tables) {
            val ref = db.allTables().flatMap { it.foreignKeys }.firstOrNull { it.refTable === t && it.table !in tables }
            if (ref != null) {
                if (!st.cascade) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot truncate a table referenced in a foreign key constraint").withDetail("Table \"${ref.table.name}\" references \"${t.name}\".").also { it.hint = "Truncate table \"${ref.table.name}\" at the same time, or use TRUNCATE ... CASCADE." }
                throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "TRUNCATE ... CASCADE is not supported yet")
            }
        }
        val snap = s.snapshot()
        for (t in tables) {
            for (v in t.data.scan().filter { it.visibleTo(snap) }) s.dml.claim(t, v) { true }
            if (st.restartIdentity) t.ownedSequences.forEach { it.restart() }
            t.data.layout.reset(); t.data.indexEntries = 0          // TRUNCATE gives the table a new, empty file
        }
        return Result.Command("TRUNCATE TABLE")
    }

    // ---- ALTER TABLE --------------------------------------------------------------------------------------------------------------------

    fun alterTable(st: S.AlterTable): Result {
        val schema = s.schemaOf(st.table)
        replicaIdentity.refuseOnNonTable(st, schema)
        val t = db.table(schema, st.table.name) ?: ((db.view(schema, st.table.name)?.name ?: db.sequence(schema, st.table.name)?.name)?.let { nm -> st.commands.filterIsInstance<S.AlterCommand.RowSecurity>().firstOrNull()?.let { c -> throw PgException("42809", "ALTER action ${rowSecurityWords(c.kind)} cannot be performed on relation \"$nm\"").also { e -> if (db.view(schema, st.table.name) != null) e.detail = "This operation is not supported for views." } } }) ?: if (st.ifExists) return Result.Command("ALTER TABLE") else throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${st.table}\" does not exist")
        if (st.foreign && t.foreignServer == null) throw PgException("42809", "\"${t.name}\" is not a foreign table")
        for (cmd in st.commands) {
            val wasCheck = cmd is S.AlterCommand.DropConstraint && t.checks.any { it.name == cmd.name }
            inheritance.guard(t, cmd, st.only)
            applyAlter(t, cmd)
            if (t.partitionKey != null) {
                propagate(t, cmd)
            } else if (!st.only && t.inheritChildren.isNotEmpty()) {
                inheritance.propagate(t, cmd, wasCheck)
            }
        }
        return Result.Command("ALTER TABLE")
    }

    /** A column-level change to a partitioned table applies to its partitions too. */
    private fun propagate(t: Table, cmd: S.AlterCommand) {
        val everywhere = cmd is S.AlterCommand.AddColumn || cmd is S.AlterCommand.DropColumn || cmd is S.AlterCommand.SetNotNull || cmd is S.AlterCommand.DropNotNull || cmd is S.AlterCommand.SetDefault ||
            cmd is S.AlterCommand.RenameColumn || cmd is S.AlterCommand.AlterType || cmd is S.AlterCommand.DropConstraint || (cmd is S.AlterCommand.AddConstraint && cmd.constraint !is S.TableConstraint.PrimaryKey && cmd.constraint !is S.TableConstraint.Unique && cmd.constraint !is S.TableConstraint.ForeignKey)
        val unique = cmd is S.AlterCommand.AddConstraint && (cmd.constraint is S.TableConstraint.PrimaryKey || cmd.constraint is S.TableConstraint.Unique)
        if (!everywhere && !unique) return
        for (p in t.partitions) {
            val c = if (unique) S.AlterCommand.AddConstraint((cmd as S.AlterCommand.AddConstraint).constraint.let { k -> when (k) { is S.TableConstraint.PrimaryKey -> k.copy(name = null); is S.TableConstraint.Unique -> k.copy(name = null); else -> k } }) else cmd
            applyAlter(p.table, c); if (p.table.partitionKey != null) propagate(p.table, c)
        }
    }

    private fun applyAlter(t: Table, cmd: S.AlterCommand) { applyAlter0(t, cmd); syncNotNull(t) }

    private fun applyAlter0(t: Table, cmd: S.AlterCommand) {
        when (cmd) {
            is S.AlterCommand.AddIdentity -> addIdentity(t, cmd)
            is S.AlterCommand.SetIdentity -> setIdentity(t, cmd)
            is S.AlterCommand.DropIdentity -> dropIdentity(t, cmd)
            is S.AlterCommand.ForeignOptions -> {
                if (t.foreignServer == null) throw PgException("42809", "\"${t.name}\" is not a foreign table")
                s.foreignTables.alterOptions(t, cmd)
            }
            is S.AlterCommand.ColumnForeignOptions -> {
                if (t.foreignServer == null) throw PgException("42809", "\"${t.name}\" is not a foreign table")
                s.foreignTables.alterColumnOptions(t, cmd)
            }
            is S.AlterCommand.Inherit -> inheritance.inherit(t, cmd.parent)
            is S.AlterCommand.NoInherit -> inheritance.noInherit(t, cmd.parent)
            is S.AlterCommand.AttachPartition -> attachPartition(t, cmd)
            is S.AlterCommand.DetachPartition -> detachPartition(t, cmd)
            is S.AlterCommand.AddColumn -> { addColumn(t, cmd); cmd.column.notNullName?.let { n -> if (cmd.column.notNull) t.notNullNames[cmd.column.name] = n } }
            is S.AlterCommand.DropColumn -> dropColumn(t, cmd)
            is S.AlterCommand.AddConstraint -> { val before = run { val sn = s.snapshot(); t.data.scan().any { it.visibleTo(sn) } }; addConstraint(t, cmd.constraint); if (cmd.constraint is S.TableConstraint.PrimaryKey || cmd.constraint is S.TableConstraint.Unique) { noteIndexBuilt(t); if (before) t.constraints.lastOrNull()?.let { t.bulkBuilt += it.name } } }
            is S.AlterCommand.DropConstraint -> dropConstraint(t, cmd)
            is S.AlterCommand.SetNotNull -> setNotNull(t, cmd.column, true)
            is S.AlterCommand.DropNotNull -> {
                replicaIdentity.requireNotKeyColumn(t, cmd.column)
                setNotNull(t, cmd.column, false)
            }
            is S.AlterCommand.SetDefault -> setDefault(t, cmd)
            is S.AlterCommand.RenameColumn -> renameColumn(t, cmd)
            is S.AlterCommand.RenameConstraint -> renameConstraint(t, cmd)
            is S.AlterCommand.Ignored -> {
                if (t.foreignServer != null && cmd.what in setOf("AT_SetRelOptions", "AT_ResetRelOptions")) {
                    val word = if (cmd.what == "AT_SetRelOptions") "SET" else "RESET"
                    throw PgException("42809", "ALTER action $word cannot be performed on relation \"${t.name}\"")
                        .withDetail("This operation is not supported for foreign tables.")
                }
            }
            is S.AlterCommand.TriggerState -> triggerState(t, cmd)
            is S.AlterCommand.SetLogged -> setLogged(t, cmd.logged)
            is S.AlterCommand.RowSecurity -> rowSecurity(t, cmd.kind)
            is S.AlterCommand.ReplicaIdentity -> replicaIdentity.alter(t, cmd)
            is S.AlterCommand.ClusterOn -> if (t.plainIndexes.keys.none { it == cmd.index } && t.constraints.none { it.name == cmd.index }) throw PgException(SqlState.UNDEFINED_OBJECT, "index \"${cmd.index}\" for table \"${t.name}\" does not exist") else { val old = t.clusteredOn; t.clusteredOn = cmd.index; s.undo += { t.clusteredOn = old } }
            is S.AlterCommand.AlterType -> alterType(t, cmd)
            is S.AlterCommand.RenameTable -> { val old = t.name; if (relationNameTaken(t.schema, cmd.to)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${cmd.to}\" already exists"); db.renameTable(t, cmd.to); s.undo += { db.renameTable(t, old) } }
        }
    }

    private fun replaceColumn(t: Table, i: Int, c: Column) { val before = t.columns; t.columns = t.columns.mapIndexed { j, x -> if (j == i) c else x }; s.undo += { t.columns = before } }

    private fun notIdentity(t: Table, c: Column): Nothing = throw PgException("55000", "column \"${c.name}\" of relation \"${t.name}\" is not an identity column")

    private fun addIdentity(t: Table, cmd: S.AlterCommand.AddIdentity) {
        val i = col(t, cmd.column); val c = t.columns[i]
        if (c.type !== Int2 && c.type !== Int4 && c.type !== Int8) throw PgException(SqlState.DATATYPE_MISMATCH, "identity column type must be smallint, integer, or bigint")
        if (c.identity != null) throw PgException("55000", "column \"${c.name}\" of relation \"${t.name}\" is already an identity column")
        if (!c.notNull) throw PgException("55000", "column \"${c.name}\" of relation \"${t.name}\" must be declared NOT NULL before identity can be added")
        if (c.default != null) throw PgException("55000", "column \"${c.name}\" of relation \"${t.name}\" already has a default value")
        val seq = Sequence(freeRelationName(t.schema, "${t.name}_${c.name}_seq"), cmd.options.let { if (it.dataType == null) it.copy(dataType = sequenceTypeOf(c.type)) else it })
        seq.createdBy = s.topXid; db.addSequence(t.schema, seq); s.undo += { db.dropSequence(t.schema, seq.name) }
        t.ownedSequences += seq; s.undo += { t.ownedSequences.remove(seq) }
        replaceColumn(t, i, c.copy(default = Expr.Call(QName(null, "nextval"), listOf(Expr.Const(Expr.Const.Kind.STRING, Library.quoteIdent(t.schema) + "." + Library.quoteIdent(seq.name)))), identity = cmd.kind))
    }

    private fun setIdentity(t: Table, cmd: S.AlterCommand.SetIdentity) {
        val i = col(t, cmd.column); val c = t.columns[i]
        if (c.identity == null) notIdentity(t, c)
        if (cmd.kind != null) replaceColumn(t, i, c.copy(identity = cmd.kind))
        val o = cmd.options
        if (o != S.SequenceOptions() || cmd.restart) {
            val seq = t.ownedSequences.firstOrNull { it.name == identitySequenceName(t, c) } ?: throw PgException("55000", "column \"${c.name}\" of relation \"${t.name}\" has no identity sequence")
            val before = seq.alter(o)
            s.undo += { seq.restore(before) }
            if (cmd.restart) { val prior = seq.position(); val priorRestart = seq.restartAt; seq.restart(cmd.restartWith); s.undo += { seq.moveTo(prior); seq.restartAt = priorRestart } }
        }
    }

    /** The name of the sequence behind an identity column: the one its default `nextval` call names. */
    private fun identitySequenceName(t: Table, c: Column): String? =
        ((c.default as? Expr.Call)?.args?.firstOrNull() as? Expr.Const)?.text?.let { QualifiedNames.parse(it).last() }

    private fun dropIdentity(t: Table, cmd: S.AlterCommand.DropIdentity) {
        val i = col(t, cmd.column); val c = t.columns[i]
        if (c.identity == null) { if (cmd.ifExists) return; notIdentity(t, c) }
        val seqName = (c.default as? Expr.Call)?.args?.firstOrNull()?.let { (it as? Expr.Const)?.text?.substringAfter('.') }
        replaceColumn(t, i, Column(c.name, c.type, c.notNull, null, null, c.generated, c.domain))
        t.ownedSequences.firstOrNull { it.name == seqName }?.let { q -> t.ownedSequences.remove(q); db.dropSequence(t.schema, q.name); s.undo += { db.addSequence(t.schema, q); t.ownedSequences.add(q) } }
    }

    // ---- partitioning ---------------------------------------------------------------------------------------------------------------

    /** Unique and primary keys of a partitioned table must contain every partition key column: that is what lets each partition enforce them alone. */
    private fun requireKey(t: Table, c: UniqueConstraint) {
        val key = t.partitionKey ?: return
        val kind = if (c.primary) "PRIMARY KEY" else "UNIQUE"
        if (c.keyExprs != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unsupported $kind constraint with partition key definition").withDetail("$kind constraints cannot be used when partition keys include expressions.")
        val missing = key.columns.firstOrNull { it !in c.columns } ?: return
        throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unique constraint on partitioned table must include all partitioning columns")
            .withDetail("$kind constraint on table \"${t.name}\" lacks column \"${t.columns[missing].name}\" which is part of the partition key.")
    }

    private fun boundValue(parent: Table, colIndex: Int, e: Expr, allowMarkers: Boolean): Any? {
        if (e is Expr.ColumnRef && e.qualifier == null) {
            if (e.name == "minvalue" && allowMarkers) return PartitionBound.MIN
            if (e.name == "maxvalue" && allowMarkers) return PartitionBound.MAX
        }
        if (e is Expr.Const && e.kind == Expr.Const.Kind.NULL) return null
        val an = Analyzer(s.session)
        val b = an.coerce(an.bind(e, Scope.EMPTY), parent.columns[colIndex].type, assignment = true, what = "partition bound")
        return b.eval(emptyArray(), EvalContext(emptyArray(), s))          // a bound may call a stable or volatile function (current_timestamp); it is evaluated once, now
    }

    private fun toBound(parent: Table, name: String, spec: S.PartitionBoundSpec): PartitionBound {
        val key = parent.partitionKey!!
        if (spec.default) return PartitionBound.Default
        if (spec.strategy != key.strategy) throw PgException("42P17", "invalid bound specification for a ${key.strategy.lowercase()} partition").also { it.hint = "Specify a ${key.strategy.lowercase()} partition bound for a ${key.strategy.lowercase()} partitioned table." }
        return when (key.strategy) {
            "RANGE" -> {
                if (spec.lower.size != key.columns.size) throw PgException("42P17", "FROM must specify exactly one value per partitioning column")
                if (spec.upper.size != key.columns.size) throw PgException("42P17", "TO must specify exactly one value per partitioning column")
                val from = spec.lower.mapIndexed { i, e -> boundValue(parent, key.columns[i], e, true) }
                val to = spec.upper.mapIndexed { i, e -> boundValue(parent, key.columns[i], e, true) }
                if (from.any { it == null } || to.any { it == null }) throw PgException("42601", "cannot specify NULL in range bound")
                if (Partitions.rangeCompare(from, to) >= 0) throw PgException("42P17", "empty range bound specified for partition \"$name\"").withDetail("Specified lower bound (${spec.lower.joinToString(", ") { Deparse.expr(it) }}) is greater than or equal to upper bound (${spec.upper.joinToString(", ") { Deparse.expr(it) }}).")
                PartitionBound.Range(from, to)
            }
            "LIST" -> PartitionBound.Values(spec.values.map { boundValue(parent, key.columns[0], it, false) })
            else -> {
                val m = spec.modulus ?: 0          // the parser leaves out a zero, so a missing modulus is `modulus 0`
                val r = spec.remainder ?: 0
                if (m <= 0) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "modulus for hash partition must be an integer value greater than zero")
                if (r < 0 || r >= m) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "remainder for hash partition must be less than modulus")
                PartitionBound.Hash(m, r)
            }
        }
    }

    /** Refuses a bound that overlaps a partition already there, or a second default partition. */
    private fun checkSiblings(parent: Table, name: String, bound: PartitionBound) {
        for (p in parent.partitions) {
            if (bound === PartitionBound.Default && p.bound === PartitionBound.Default) throw PgException("42P17", "partition \"$name\" conflicts with existing default partition \"${p.table.name}\"")
            if (Partitions.overlap(bound, p.bound)) throw PgException("42P17", "partition \"$name\" would overlap partition \"${p.table.name}\"")
        }
    }

    private fun link(parent: Table, child: Table, bound: PartitionBound) {
        parent.partitions += Partition(child, bound); child.partitionParent = parent; child.partitionBound = bound
        s.undo += { parent.partitions.removeIf { it.table === child }; child.partitionParent = null; child.partitionBound = null }
    }

    /** `table.column%TYPE` as a type reference to the column's own type (null when [ref] is not a %TYPE reference). */
    private fun percentType(ref: TypeRef): TypeRef? {
        if (!ref.name.endsWith("%type")) return null
        val parts = ref.name.removeSuffix("%type").split(".")
        if (parts.size < 2) throw PgException(SqlState.SYNTAX_ERROR, "invalid type name \"${ref.name}\"")
        val table = s.tableOf(QName(parts.getOrNull(parts.size - 3), parts[parts.size - 2]))
        val col = table.columnIndex(parts.last()).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${parts.last()}\" of relation \"${table.name}\" does not exist") }
        return TypeRef(table.columns[col].type.name, emptyList(), ref.isArray)
    }

    /** `CREATE TABLE child PARTITION OF parent FOR VALUES ...`: the parent's columns, constraints and indexes are copied; rows are routed here by [bound]. */
    private fun createPartition(st: S.CreateTable): Result {
        val parent = s.tableOf(st.partitionOf!!)
        if (parent.partitionKey == null) throw PgException("42809", "\"${parent.name}\" is not partitioned")
        val schema = s.createSchemaOf(st.name)
        if (db.table(schema, st.name.name) != null || db.view(schema, st.name.name) != null) {
            if (st.ifNotExists) return Result.Command("CREATE TABLE")
            throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.name.name}\" already exists")
        }
        val bound = toBound(parent, st.name.name, st.bound!!)
        checkSiblings(parent, st.name.name, bound)
        // column options (`b NOT NULL`, `b DEFAULT 1`, `b PRIMARY KEY`, `b CHECK (...)`) refine the columns the partition inherits
        val childColumns = parent.columns.toMutableList()
        for ((k, d) in st.columns.withIndex()) {
            if (st.columns.subList(0, k).any { it.name == d.name }) throw PgException(SqlState.DUPLICATE_COLUMN, "column \"${d.name}\" specified more than once")
            val i = childColumns.indexOfFirst { it.name == d.name }
            if (i < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${d.name}\" does not exist")
            if (d.identity != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "identity columns are not supported on partitions")
            if (d.references != null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "REFERENCES in a column option of CREATE TABLE ... PARTITION OF is not supported yet")
            val collation = d.collation?.let { n -> Collations.canonical(n) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"$n\" for encoding \"UTF8\" does not exist") }
            if (d.generated != null && childColumns[i].generated == null) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "child column \"${d.name}\" specifies generation expression").also { it.hint = "A child table column cannot be generated unless its parent column is." }
            childColumns[i] = childColumns[i].copy(notNull = childColumns[i].notNull || d.notNull || d.primaryKey, default = d.default ?: childColumns[i].default, collation = collation ?: childColumns[i].collation)
        }
        val child = Table(schema, st.name.name, childColumns, ArrayList())
        if (isTempSchema(schema)) child.onCommit = st.onCommit ?: "PRESERVE"
        child.unlogged = st.persistence == 'u'
        for (c in parent.constraints) {
            val cols = c.columns
            val name = when {
                c.primary -> freeKeyName(schema, makeObjectName(child.name, null, "pkey"), child)
                c.keyExprs != null || c.isIndex -> "${child.name}_${if (cols.isNotEmpty()) cols.joinToString("_") { child.columns[it].name } else c.name.removePrefix(parent.name + "_")}_idx".let { if (indexExists(schema, it)) makeObjectName(child.name, c.name, "idx") else it }
                else -> freeKeyName(schema, nameOf(child, cols, "key"), child)
            }
            child.constraints += UniqueConstraint(name, cols, c.primary, c.isIndex, c.keyExprs, c.where, c.deferrable, c.initiallyDeferred)
        }
        child.checks += parent.checks.map { CheckConstraint(it.name, it.expr) }
        for (d in st.columns) {
            val idx = child.columnIndex(d.name)
            if (d.primaryKey || d.unique) {
                if (d.primaryKey && child.constraints.any { it.primary }) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "multiple primary keys for table \"${child.name}\" are not allowed")
                child.constraints += UniqueConstraint(
                    if (d.primaryKey) d.pkName ?: freeKeyName(schema, makeObjectName(child.name, null, "pkey"), child) else d.uniqueName ?: freeKeyName(schema, makeObjectName(child.name, d.name, "key"), child),
                    listOf(idx), d.primaryKey, false, null, null, d.keyDeferrable, d.keyInitiallyDeferred)
            }
            d.check?.let { child.checks += CheckConstraint(d.checkName ?: makeObjectName(child.name, d.name, "check"), it) }
        }
        for ((n, cols) in parent.plainIndexes) { val nn = "${child.name}_${cols.joinToString("_") { child.columns[it].name }}_idx"; child.plainIndexes[if (indexExists(schema, nn)) makeObjectName(child.name, n, "idx") else nn] = cols }
        for (fk in parent.foreignKeys) child.foreignKeys += ForeignKey(fk.name, child, fk.columns, fk.refTable, fk.refColumns, fk.onDelete, fk.onUpdate, fk.deferrable, fk.initiallyDeferred)
        for (c in st.constraints) when (c) {
            is S.TableConstraint.Check -> child.checks += CheckConstraint(c.name ?: makeObjectName(child.name, null, "check"), c.expr)
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "only CHECK constraints can be added in CREATE TABLE ... PARTITION OF")
        }
        st.partitionBy?.let { pb -> child.partitionKey = PartitionKey(pb.strategy, pb.columns.map { colIdx(child, it) }); for (c in child.constraints) requireKey(child, c) }
        child.createdBy = s.topXid
        db.addTable(child); s.undo += { db.dropTable(child) }
        link(parent, child, bound)
        syncNotNull(child)          // after the link: a partition takes its parent's constraint names
        return Result.Command("CREATE TABLE")
    }

    private fun attachPartition(parent: Table, cmd: S.AlterCommand.AttachPartition) {
        if (parent.partitionKey == null) throw PgException("42809", "table \"${parent.name}\" is not partitioned")
        val child = s.tableOf(cmd.table)
        if (child.partitionParent != null) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "\"${child.name}\" is already a partition")
        if (child === parent) throw PgException("42P07", "circular inheritance not allowed").withDetail("\"${child.name}\" is already a child of \"${parent.name}\".")
        for (c in parent.columns) {
            val cc = child.columns.firstOrNull { it.name == c.name } ?: throw PgException(SqlState.DATATYPE_MISMATCH, "table \"${child.name}\" is missing column \"${c.name}\"")
            if (cc.type.oid != c.type.oid) throw PgException(SqlState.DATATYPE_MISMATCH, "child table \"${child.name}\" has different type for column \"${c.name}\"")
        }
        for (cc in child.columns) if (parent.columns.none { it.name == cc.name }) throw PgException(SqlState.DATATYPE_MISMATCH, "table \"${child.name}\" contains column \"${cc.name}\" not found in parent \"${parent.name}\"").withDetail("The new partition may contain only the columns present in parent.")
        if (child.columns.map { it.name } != parent.columns.map { it.name }) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "attaching a table whose columns are in a different order than the parent's is not supported yet")
        val bound = toBound(parent, child.name, cmd.bound)
        checkSiblings(parent, child.name, bound)
        // the rows already there must fit the bound
        val snap = s.snapshot()
        val key = parent.partitionKey!!
        if (bound !== PartitionBound.Default) for (v in child.data.scan()) if (v.visibleTo(snap) && !Partitions.fits(bound, key.columns.map { v.values[it] }))
            throw PgException(SqlState.CHECK_VIOLATION, "partition constraint of relation \"${child.name}\" is violated by some row")
        // the parent's unique keys and checks must hold on the new partition
        for (c in parent.constraints.filter { !it.isIndex }) if (child.constraints.none { it.columns == c.columns && it.primary == c.primary && it.keyExprs == null }) {
            addUnique(child, UniqueConstraint(freeKeyName(child.schema, if (c.primary) makeObjectName(child.name, null, "pkey") else nameOf(child, c.columns, "key"), child), c.columns, c.primary, false, null, null, c.deferrable, c.initiallyDeferred))
        }
        for (ck in parent.checks) if (child.checks.none { it.name == ck.name }) { child.checks += CheckConstraint(ck.name, ck.expr); s.undo += { child.checks.removeIf { it.name == ck.name } } }
        link(parent, child, bound)
    }

    private fun detachPartition(parent: Table, cmd: S.AlterCommand.DetachPartition) {
        val child = s.tableOf(cmd.table)
        val p = parent.partitions.firstOrNull { it.table === child } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${child.name}\" is not a partition of relation \"${parent.name}\"")
        parent.partitions.remove(p); child.partitionParent = null; child.partitionBound = null
        s.undo += { parent.partitions += p; child.partitionParent = parent; child.partitionBound = p.bound }
    }

    private fun col(t: Table, n: String): Int = t.columnIndex(n).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$n\" of relation \"${t.name}\" does not exist") }

    /** Rewrites every stored row with [f] and the table's column list to [newColumns]; the old state returns on rollback. */
    private fun rewrite(t: Table, newColumns: List<Column>, f: (Array<Any?>) -> Array<Any?>) {
        val oldColumns = t.columns
        val oldRows = java.util.IdentityHashMap<RowVersion, Array<Any?>>()
        synchronized(t.data.lock) { for (v in t.data.scan()) { oldRows[v] = v.values; v.values = f(v.values) } }
        t.columns = newColumns
        s.undo += { t.columns = oldColumns; synchronized(t.data.lock) { for ((v, vals) in oldRows) v.values = vals } }
    }

    private fun addColumn(t: Table, cmd: S.AlterCommand.AddColumn) {
        if (t.columnIndex(cmd.column.name) >= 0) { if (cmd.ifNotExists) return; throw PgException(SqlState.DUPLICATE_COLUMN, "column \"${cmd.column.name}\" of relation \"${t.name}\" already exists") }
        val seqs = ArrayList<Sequence>()
        val analyzer = Analyzer(s.session)
        val column = makeColumn(cmd.column, t.name, t.schema, analyzer, seqs)
        val default = column.effectiveDefault?.let { analyzer.coerce(analyzer.bind(it, Scope.EMPTY), column.type, assignment = true) }
        val ctx = EvalContext(emptyArray(), s)
        if (column.notNull && default == null && t.data.scan().any { s.dml.alive(it) }) throw PgException(SqlState.NOT_NULL_VIOLATION, "column \"${column.name}\" of relation \"${t.name}\" contains null values")
        seqs.forEach { it.createdBy = s.topXid; s.db.addSequence(t.schema, it); t.ownedSequences += it; s.undo += { s.db.dropSequence(t.schema, it.name); t.ownedSequences.remove(it) } }
        val genBound = column.generated?.let { g -> val an = Analyzer(s.session); an.coerce(an.bind(g, Scope(t.columns.mapIndexed { i, c -> ScopeColumn(t.name, c.name, c.type, i) })), column.type, assignment = true) }
        rewrite(t, t.columns + column) { old -> old.copyOf(old.size + 1).also { it[old.size] = if (genBound != null) genBound.eval(old, ctx) else default?.eval(emptyArray(), ctx) } }
        val i = t.columns.size - 1
        if (cmd.column.primaryKey && t.constraints.any { it.primary }) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "multiple primary keys for table \"${t.name}\" are not allowed")
        if (cmd.column.primaryKey) addUnique(t, UniqueConstraint(cmd.column.pkName ?: freeKeyName(t.schema, makeObjectName(t.name, null, "pkey"), t), listOf(i), true))
        if (cmd.column.unique) addUnique(t, UniqueConstraint(cmd.column.uniqueName ?: freeKeyName(t.schema, makeObjectName(t.name, column.name, "key"), t), listOf(i), false, deferrable = cmd.column.keyDeferrable, initiallyDeferred = cmd.column.keyInitiallyDeferred))
        cmd.column.check?.let { val c = CheckConstraint(cmd.column.checkName ?: freeConstraintName(t, makeObjectName(t.name, column.name, "check")), it); t.checks += c; s.undo += { t.checks.remove(c) } }
        cmd.column.references?.let { addForeignKey(t, it, s.db, null) }
    }

    private fun renameConstraint(t: Table, cmd: S.AlterCommand.RenameConstraint) {
        val uc = t.constraints.firstOrNull { it.name == cmd.from && !it.isIndex }; val fk = t.foreignKeys.firstOrNull { it.name == cmd.from }; val ck = t.checks.firstOrNull { it.name == cmd.from }
        if (uc == null && fk == null && ck == null) throw PgException(SqlState.UNDEFINED_OBJECT, "constraint \"${cmd.from}\" for table \"${t.name}\" does not exist")
        if (uc != null && relationNameTaken(t.schema, cmd.to)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${cmd.to}\" already exists")       // a key constraint owns an index, which shares the namespace of relations
        if (t.constraints.any { it.name == cmd.to } || t.foreignKeys.any { it.name == cmd.to } || t.checks.any { it.name == cmd.to })
            throw PgException("42710", "constraint \"${cmd.to}\" for relation \"${t.name}\" already exists")
        uc?.let { it.name = cmd.to }; fk?.let { it.name = cmd.to }; ck?.let { it.name = cmd.to }
        s.undo += { uc?.let { it.name = cmd.from }; fk?.let { it.name = cmd.from }; ck?.let { it.name = cmd.from } }
    }

    internal fun dropColumn(t: Table, cmd: S.AlterCommand.DropColumn) {
        val i = t.columnIndex(cmd.name)
        if (i < 0) { if (cmd.ifExists) return; throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${cmd.name}\" of relation \"${t.name}\" does not exist") }
        if (t.partitionKey?.columns?.contains(i) == true) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "cannot drop column \"${cmd.name}\" because it is part of the partition key of relation \"${t.name}\"")
        t.policies.firstOrNull { cmd.name in it.columns }?.let { p ->
            if (!cmd.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop column ${cmd.name} of table ${t.name} because other objects depend on it").withDetail("policy ${p.name} on table ${t.name} depends on column ${cmd.name} of table ${t.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            val gone = t.policies.filter { cmd.name in it.columns }; t.policies.removeAll(gone); s.undo += { t.policies.addAll(gone) }
        }
        s.publications.dropColumn(t, cmd.name, cmd.cascade)
        val referencing = s.db.allTables().filter { o -> o.foreignKeys.any { it.refTable === t && i in it.refColumns } }
        if (referencing.isNotEmpty() && !cmd.cascade)
            throw PgException("2BP01", "cannot drop column ${cmd.name} of table ${t.name} because other objects depend on it").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
        s.statistics.dropFor(t, cmd.name)          // statistics that name the column go with it
        for (o in referencing) { val gone = o.foreignKeys.filter { it.refTable === t && i in it.refColumns }; o.foreignKeys.removeAll(gone.toSet()); s.undo += { o.foreignKeys.addAll(gone) } }          // CASCADE: foreign keys on the column go with it
        // like Postgres, dropping a column takes with it the indexes, unique and foreign-key constraints and check constraints that involve it
        val dropCons = t.constraints.filter { i in it.columns }; val dropFks = t.foreignKeys.filter { i in it.columns }
        val dropIdx = t.plainIndexes.filter { i in it.value }.map { it.key to it.value }
        val dropIdxData = dropIdx.associate { it.first to t.plainData.remove(it.first) }
        t.constraints.removeAll(dropCons.toSet()); t.foreignKeys.removeAll(dropFks.toSet()); dropIdx.forEach { t.plainIndexes.remove(it.first) }
        s.undo += { t.constraints.addAll(dropCons); t.foreignKeys.addAll(dropFks); dropIdx.forEach { (n, cols) -> t.plainIndexes[n] = cols; dropIdxData[n]?.let { d -> t.plainData[n] = d } } }
        val shift: (Int) -> Int = { if (it > i) it - 1 else it }
        val oldCons = t.constraints.map { it to it.columns }; val oldFks = s.db.allTables().flatMap { it.foreignKeys }.map { Triple(it, it.columns, it.refColumns) }
        val goneName = t.columns[i].name
        val goneColumn = DroppedColumn(
            t.attnum(i), t.columns[i].type, t.columns[i].collation,
            t.columnInhCount[goneName] ?: 0, goneName !in t.columnInheritedOnly,
        )
        rewrite(t, t.columns.filterIndexed { j, _ -> j != i }) { old -> old.filterIndexed { j, _ -> j != i }.toTypedArray() }
        t.dropped += goneColumn
        s.undo += { t.dropped.remove(goneColumn) }
        oldCons.forEach { (c, cols) -> c.columns = cols.map(shift) }
        oldFks.forEach { (fk, cols, refs) -> if (fk.table === t) fk.columns = cols.map(shift); if (fk.refTable === t) fk.refColumns = refs.map(shift) }
        t.plainIndexes.replaceAll { _, cols -> cols.map(shift) }
        t.partitionKey?.let { k -> val old = t.partitionKey; t.partitionKey = PartitionKey(k.strategy, k.columns.map(shift)); s.undo += { t.partitionKey = old } }
        val goneChecks = t.checks.filter { ck -> try { Analyzer(s.session).bind(ck.expr, Queries.scopeOf(t, null)); false } catch (e: PgException) { true } }
        t.checks.removeAll(goneChecks.toSet()); s.undo += { t.checks.addAll(goneChecks) }
        ensureViewsStillWork(t, "drop column ${cmd.name}", cmd.cascade)
        s.undo += { oldCons.forEach { (c, cols) -> c.columns = cols }; oldFks.forEach { (fk, cols, refs) -> fk.columns = cols; fk.refColumns = refs } }
    }

    /** The name PostgreSQL gives an index element: the column, the function name of a call, or `expr`. */
    private fun exclusionPart(e: Expr): String = when (e) { is Expr.ColumnRef -> e.name; is Expr.Call -> e.name.name; else -> "expr" }

    private fun addExclusion(t: Table, c: S.TableConstraint.Exclusion) {
        if (c.method != "gist" && c.method != "btree" && c.method != "spgist") throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "exclusion constraints with access method \"${c.method}\" are not supported")
        val name = c.name ?: run {
            val base = t.name + "_" + c.elements.joinToString("_") { exclusionPart(it.expr) } + "_excl"
            var n = base.take(63); var i = 0
            while (t.exclusions.any { it.name == n } || t.constraints.any { it.name == n } || t.plainIndexes.containsKey(n)) { i++; n = base.take(63 - 1 - i.toString().length) + i }
            n
        }
        if (c.method == "btree") for (e in c.elements) if (e.op !in setOf("=", "<", ">", "<=", ">=")) {
            val ty = ExclusionConstraint(name, c.method, listOf(ExclusionElement(e.expr, e.op, "")), null, false, false).bound(t, s.session).keys[0].type
            val (fam, sig) = if (ty is RangeType) "range_ops" to "anyrange" else (if (ty === Text || TypeSupport.isTextLike(ty)) "text_ops" else "integer_ops") to TypeSupport.display(ty)
            throw PgException("42809", "operator ${e.op}($sig,$sig) is not a member of operator family \"$fam\"")
        }
        val ex = ExclusionConstraint(name, c.method, c.elements.map { ExclusionElement(it.expr, it.op, Deparse.expr(it.expr)) }, c.where, c.deferrable, c.initiallyDeferred)
        val bound = ex.bound(t, s.session)             // names and operators must make sense
        if (c.method == "gist") for ((i, k) in bound.keys.withIndex()) {
            val ty = k.type
            val builtin = ty is RangeType || ty === Inet || ty === Cidr || ty === TsVectorType || ty === TsQueryType
            if (!builtin && !s.db.extensions.containsKey("btree_gist")) throw PgException(SqlState.UNDEFINED_OBJECT, "data type ${TypeSupport.display(ty)} has no default operator class for access method \"gist\"").also { it.hint = "You must specify an operator class for the index or define a default operator class for the data type." }
        }
        // existing rows must already satisfy it
        val snap = s.snapshot(); val ctx = EvalContext(emptyArray(), s)
        for (v in t.data.scan().filter { it.visibleTo(snap) }) {
            val k = s.dml.exclusionKey(t, ex, v.values, ctx) ?: continue
            ex.index[k]?.firstOrNull { s.dml.exclusionConflicts(t, ex, v.values, it.values, ctx) }?.let { throw s.dml.exclusionViolation(t, ex, v.values, it.values, ctx, "could not create exclusion constraint") }
            ex.index.computeIfAbsent(k) { ArrayList() }.add(v)
        }
        t.exclusions += ex
        s.undo += { t.exclusions.remove(ex) }
    }

    /** `ADD CONSTRAINT [name] PRIMARY KEY | UNIQUE USING INDEX ix`: the unique index becomes the constraint (and is renamed to its name). */
    private fun useIndex(t: Table, indexName: String, name: String?, primary: Boolean, deferrable: Boolean, initiallyDeferred: Boolean) {
        val ix = t.constraints.firstOrNull { it.isIndex && it.name == indexName }
        if (ix == null) {
            if (t.plainIndexes.containsKey(indexName)) throw PgException("42809", "\"$indexName\" is not a unique index").also { it.detail = "Cannot create a primary key or unique constraint using such an index." }
            throw PgException(SqlState.UNDEFINED_OBJECT, "index \"$indexName\" does not exist")
        }
        if (ix.where != null) throw PgException("42809", "\"$indexName\" is a partial index").also { it.detail = "Cannot create a primary key or unique constraint using such an index." }
        if (!ix.keyExprs.isNullOrEmpty()) throw PgException("42809", "index \"$indexName\" contains expressions").also { it.detail = "Cannot create a primary key or unique constraint using such an index." }
        if (primary && t.constraints.any { it.primary }) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "multiple primary keys for table \"${t.name}\" are not allowed")
        val newName = name ?: indexName
        if (newName != indexName) requireFreeConstraintName(t, newName)
        if (newName != indexName && relationNameTaken(t.schema, newName)) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"$newName\" already exists")
        if (primary) { val before = t.columns; makeNotNull(t, ix.columns); s.undo += { t.columns = before } }
        val nc = UniqueConstraint(newName, ix.columns, primary, false, null, null, deferrable, initiallyDeferred)
        nc.index.putAll(ix.index)
        t.constraints.remove(ix); t.constraints += nc
        s.undo += { t.constraints.remove(nc); t.constraints += ix }
    }

    private fun addConstraint(t: Table, c: S.TableConstraint) {
        if (t.foreignServer != null) s.foreignTables.refuseConstraint(c)
        when (c) {
            is S.TableConstraint.Exclusion -> addExclusion(t, c)
            is S.TableConstraint.NotNull -> {
                val i = col(t, c.column)
                if (!t.columns[i].notNull) setNotNull(t, c.column, true)
                if (keepsNotNullNames && c.name != null && t.notNullNames[c.column] != c.name) {
                    if (constraintNameTaken(t.schema, c.name)) throw PgException("42710", "constraint \"${c.name}\" for relation \"${t.name}\" already exists")
                    val before = LinkedHashMap(t.notNullNames); t.notNullNames[c.column] = c.name; s.undo += { t.notNullNames.clear(); t.notNullNames.putAll(before) }
                }
            }
            is S.TableConstraint.PrimaryKey -> {
                c.usingIndex?.let { useIndex(t, it, c.name, true, c.deferrable, c.initiallyDeferred); return }
                if (t.constraints.any { it.primary }) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "multiple primary keys for table \"${t.name}\" are not allowed")
                val cols = c.columns.map { colIdx(t, it) }
                if (t.data.scan().any { v -> s.dml.alive(v) && cols.any { v.values[it] == null } }) throw PgException(SqlState.NOT_NULL_VIOLATION, "column \"${t.columns[cols.first()].name}\" of relation \"${t.name}\" contains null values")
                val before = t.columns; makeNotNull(t, cols); s.undo += { t.columns = before }
                addUnique(t, UniqueConstraint(c.name ?: freeKeyName(t.schema, makeObjectName(t.name, null, "pkey"), t), cols, true, deferrable = c.deferrable, initiallyDeferred = c.initiallyDeferred))
            }
            is S.TableConstraint.Unique -> { if (c.usingIndex != null) { useIndex(t, c.usingIndex!!, c.name, false, c.deferrable, c.initiallyDeferred); return }; val cols = c.columns.map { colIdx(t, it) }; addUnique(t, UniqueConstraint(c.name ?: freeKeyName(t.schema, nameOf(t, cols, "key"), t), cols, false, deferrable = c.deferrable, initiallyDeferred = c.initiallyDeferred)) }
            is S.TableConstraint.ForeignKey -> { addForeignKey(t, c, s.db, null); val fk = t.foreignKeys.last(); s.undo += { t.foreignKeys.remove(fk) } }
            is S.TableConstraint.Check -> {
                val name = c.name?.also { requireFreeConstraintName(t, it) } ?: freeConstraintName(t, firstColumn(c.expr)?.let { makeObjectName(t.name, it, "check") } ?: makeObjectName(t.name, null, "check"))
                val an = Analyzer(s.session); val bound = an.boolean(an.bind(c.expr, Queries.scopeOf(t, null)))
                val ctx = EvalContext(emptyArray(), s)
                t.data.scan().filter { s.dml.alive(it) }.firstOrNull { bound.eval(it.values, ctx) == false }?.let { throw PgException(SqlState.CHECK_VIOLATION, "check constraint \"$name\" of relation \"${t.name}\" is violated by some row") }
                val ck = CheckConstraint(name, c.expr); t.checks += ck; s.undo += { t.checks.remove(ck) }
            }
        }
    }

    private fun dropConstraint(t: Table, cmd: S.AlterCommand.DropConstraint) {
        t.notNullNames.entries.firstOrNull { it.value == cmd.name }?.let { (column, _) -> setNotNull(t, column, false); return }          // dropping the constraint makes the column nullable
        t.constraints.firstOrNull { it.name == cmd.name && !it.isIndex }?.let { c ->
            if (s.db.allTables().any { o -> o.foreignKeys.any { it.refTable === t && it.refColumns == c.columns } }) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop constraint ${cmd.name} on table ${t.name} because other objects depend on it")
            t.constraints.remove(c); s.undo += { t.constraints += c }; return
        }
        t.foreignKeys.firstOrNull { it.name == cmd.name }?.let { fk -> t.foreignKeys.remove(fk); s.undo += { t.foreignKeys += fk }; return }
        t.checks.firstOrNull { it.name == cmd.name }?.let { ck -> t.checks.remove(ck); s.undo += { t.checks += ck }; return }
        t.exclusions.firstOrNull { it.name == cmd.name }?.let { ex -> t.exclusions.remove(ex); s.undo += { t.exclusions += ex }; return }
        t.triggers.firstOrNull { it.constraint && it.name == cmd.name }?.let { throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop constraint ${cmd.name} on table ${t.name} because trigger ${cmd.name} on table ${t.name} requires it").also { e -> e.hint = "You can drop trigger ${cmd.name} on table ${t.name} instead." } }
        if (!cmd.ifExists) throw PgException(SqlState.UNDEFINED_OBJECT, "constraint \"${cmd.name}\" of relation \"${t.name}\" does not exist")
    }

    private fun setNotNull(t: Table, column: String, on: Boolean) {
        val i = col(t, column)
        if (on && t.data.scan().any { s.dml.alive(it) && it.values[i] == null }) throw PgException(SqlState.NOT_NULL_VIOLATION, "column \"$column\" of relation \"${t.name}\" contains null values")
        if (!on && t.constraints.any { it.primary && i in it.columns }) throw PgException(SqlState.INVALID_TABLE_DEFINITION, "column \"$column\" is in a primary key")
        val before = t.columns
        t.columns = t.columns.mapIndexed { j, c -> if (j == i) c.copy(notNull = on) else c }
        s.undo += { t.columns = before }
    }

    private fun setDefault(t: Table, cmd: S.AlterCommand.SetDefault) {
        val i = col(t, cmd.column)
        if (cmd.default != null) { val an = Analyzer(s.session); an.strictSequences = true; an.coerce(an.bind(cmd.default!!, Scope.EMPTY), t.columns[i].type, assignment = true, what = "column \"${cmd.column}\"") }
        val before = t.columns
        t.columns = t.columns.mapIndexed { j, c -> if (j == i) c.copy(default = cmd.default) else c }
        s.undo += { t.columns = before }
    }

    /** `ALTER COLUMN ... TYPE`: every stored value is converted (with the USING expression if given, otherwise by an assignment cast) and the key indexes are rebuilt. */
    private object Like { const val CONSTRAINTS = 4; const val DEFAULTS = 8; const val GENERATED = 16; const val IDENTITY = 32; const val INDEXES = 64 }

    /** The columns `LIKE source` brings: names, types and NOT NULL always; defaults, generated expressions and identity only when included. */
    private fun likeColumns(src: Relation, l: S.TableLike, table: String, schema: String, seqs: MutableList<Sequence>, names: MutableSet<String>): List<Column> = src.columns.map { c ->
        if (!names.add(c.name)) throw PgException(SqlState.DUPLICATE_COLUMN, "column \"${c.name}\" specified more than once")
        var default = if (l.options and Like.DEFAULTS != 0) c.default else null
        var identity: S.IdentityKind? = null
        if (c.identity != null && l.options and Like.IDENTITY != 0) {
            val seqName = freeRelationName(schema, "${table}_${c.name}_seq", seqs.map { it.name })
            seqs += Sequence(seqName, S.SequenceOptions(dataType = sequenceTypeOf(c.type)))
            default = Expr.Call(QName(null, "nextval"), listOf(Expr.Const(Expr.Const.Kind.STRING, Library.quoteIdent(schema) + "." + Library.quoteIdent(seqName))))
            identity = c.identity
        }
        Column(c.name, c.type, c.notNull, default, identity, if (l.options and Like.GENERATED != 0) c.generated else null, c.domain)
    }

    /** CHECK constraints and indexes `LIKE source INCLUDING ...` copies, with names made for the new table. */
    private fun likeConstraints(table: Table, src: Relation, l: S.TableLike, base: Int) {
        if (src !is Table) return
        if (l.options and Like.CONSTRAINTS != 0) for (c in src.checks) table.checks += CheckConstraint(c.name, c.expr)
        if (l.options and Like.INDEXES != 0) {
            for (uc in src.constraints) {
                val cols = uc.columns.map { base + it }
                val name = freeKeyName(table.schema, if (uc.primary) makeObjectName(table.name, null, "pkey") else if (uc.isIndex) nameOf(table, cols, "idx") else nameOf(table, cols, "key"), table)
                table.constraints += UniqueConstraint(name, cols, uc.primary, uc.isIndex, uc.keyExprs, uc.where, uc.deferrable, uc.initiallyDeferred)
            }
            for ((_, cols) in src.plainIndexes) { val mapped = cols.map { base + it }; table.plainIndexes[freeKeyName(table.schema, nameOf(table, mapped, "idx"), table)] = mapped }
        }
    }

    /** A permanent table may reference only permanent tables; an unlogged one only permanent or unlogged ones. */
    private fun persistenceOf(t: Table): Char = if (isTempSchema(t.schema)) 't' else if (t.unlogged) 'u' else 'p'

    private fun checkPersistence(child: Table, parent: Table) {
        val c = persistenceOf(child); val p = persistenceOf(parent)
        if (c == 'p' && p != 'p') throw PgException("42P16", "constraints on permanent tables may reference only permanent tables")
        if (c == 'u' && p == 't') throw PgException("42P16", "constraints on unlogged tables may reference only permanent or unlogged tables")
        if (c == 't' && p != 't') throw PgException("42P16", "constraints on temporary tables may reference only temporary tables")
        if (c == 't' && parent.onCommit == "DELETE" && child.onCommit != "DELETE")
            throw PgException("0A000", "unsupported ON COMMIT and foreign key combination").withDetail("Table \"${child.name}\" references \"${parent.name}\", but they do not have the same ON COMMIT setting.")
    }

    private fun setLogged(t: Table, logged: Boolean) {
        if (logged != t.unlogged) return                       // already in that state
        if (logged) t.foreignKeys.firstOrNull { it.refTable.unlogged }?.let { throw PgException("42P16", "could not change table \"${t.name}\" to logged because it references unlogged table \"${it.refTable.name}\"") }
        else s.db.allTables().firstOrNull { o -> !o.unlogged && o.foreignKeys.any { it.refTable === t } }?.let { throw PgException("42P16", "could not change table \"${t.name}\" to unlogged because it references logged table \"${it.name}\"") }
        val was = t.unlogged
        t.unlogged = !logged; s.undo += { t.unlogged = was }
    }

    /** Whether a foreign key may join a column of type [child] to a key of type [parent]: the types compare with one equality operator, which Lethe has for the integer types and the text types (and for equal or implicitly castable types). */
    private fun fkCompatible(child: PgType, parent: PgType): Boolean =
        TypeSupport.implicitlyCastable(child, parent) || child::class == parent::class || (TypeSupport.isInteger(child) && TypeSupport.isInteger(parent)) || (TypeSupport.isTextLike(child) && TypeSupport.isTextLike(parent))

    private fun fkTypeError(name: String, childColumn: String, parentColumn: String, child: PgType, parent: PgType) =
        PgException(SqlState.DATATYPE_MISMATCH, "foreign key constraint \"$name\" cannot be implemented").withDetail("Key columns \"$childColumn\" and \"$parentColumn\" are of incompatible types: ${TypeSupport.display(child)} and ${TypeSupport.display(parent)}.")

    private fun alterType(t: Table, cmd: S.AlterCommand.AlterType) {
        val i = col(t, cmd.column)
        if (t.policies.any { cmd.column in it.columns }) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot alter type of a column used in a policy definition")
        s.publications.requireColumnFree(t, cmd.column)
        val resolvedType = TypeSupport.resolve(cmd.type)
        val newDomain = resolvedType as? com.sunbeamforce.lethe.engine.types.DomainType
        val newType = TypeSupport.unwrap(resolvedType)
        // a key column may change type while it stays comparable with the column on the other side of each foreign key
        for (fk in t.foreignKeys) for ((n, ci) in fk.columns.withIndex()) if (ci == i && !fkCompatible(newType, fk.refTable.columns[fk.refColumns[n]].type)) throw fkTypeError(fk.name, t.columns[ci].name, fk.refTable.columns[fk.refColumns[n]].name, newType, fk.refTable.columns[fk.refColumns[n]].type)
        for (o in s.db.allTables()) for (fk in o.foreignKeys) if (fk.refTable === t) for ((n, rc) in fk.refColumns.withIndex()) if (rc == i && !fkCompatible(o.columns[fk.columns[n]].type, newType)) throw fkTypeError(fk.name, o.columns[fk.columns[n]].name, t.columns[rc].name, o.columns[fk.columns[n]].type, newType)
        val an = Analyzer(s.session)
        val old = t.columns[i]
        val conv: Bound = if (cmd.using != null) an.coerce(an.bind(cmd.using!!, Queries.scopeOf(t, null)), newType, assignment = true)
            else {
                if (!TypeSupport.assignable(old.type, newType) && !TypeSupport.isTextLike(old.type)) throw PgException(SqlState.DATATYPE_MISMATCH, "column \"${cmd.column}\" cannot be cast automatically to type ${TypeSupport.display(newType)}").also { it.hint = "You might need to specify \"USING ${cmd.column}::${TypeSupport.display(newType)}\"." }
                BCast(BColumn(i, old.type, old.name), old.type, newType, assignment = false)
            }
        val ctx = EvalContext(emptyArray(), s)
        val newCollation = cmd.collation?.let { n -> Collations.canonical(n) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"$n\" for encoding \"UTF8\" does not exist") }
        val newColumns = t.columns.mapIndexed { j, c -> if (j == i) Column(c.name, newType, c.notNull, c.default, c.identity, c.generated, newDomain, newCollation ?: c.collation) else c }
        val oldIndexes = t.constraints.map { it to HashMap(it.index) }
        rewrite(t, newColumns) { row -> row.copyOf().also { r -> r[i] = if (row[i] == null && cmd.using == null) null else conv.eval(row, ctx) } }
        // keys change with the type: rebuild every unique index from the live rows
        for (c in t.constraints) {
            c.index.clear()
            for (v in t.data.scan()) { val key = s.dml.uniqueKey(t, c, v.values, ctx); if (key != null && s.dml.alive(v)) c.index.computeIfAbsent(key) { ArrayList() }.add(v) }
        }
        ensureViewsStillWork(t, "alter type of column ${cmd.column}")
        val oldPlain = HashMap(t.plainData)
        for ((n, cols) in t.plainIndexes) if (i in cols) t.rebuildPlainIndex(n)
        s.undo += { for ((c, m) in oldIndexes) { c.index.clear(); c.index.putAll(m) }; t.plainData.clear(); t.plainData.putAll(oldPlain) }
    }

    private fun renameColumn(t: Table, cmd: S.AlterCommand.RenameColumn) {
        s.statistics.renameColumn(t, cmd.from, cmd.to)
        val i = t.columnIndex(cmd.from).also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${cmd.from}\" does not exist") }
        if (t.columnIndex(cmd.to) >= 0) throw PgException(SqlState.DUPLICATE_COLUMN, "column \"${cmd.to}\" of relation \"${t.name}\" already exists")
        val before = t.columns
        t.columns = t.columns.mapIndexed { j, c -> if (j == i) c.copy(name = cmd.to) else c }
        s.undo += { t.columns = before }
        if (t.notNullNames.containsKey(cmd.from)) {          // the constraint keeps its name; only the column it is on is called something else
            val names = LinkedHashMap(t.notNullNames); t.notNullNames.clear(); names.forEach { (k, v) -> t.notNullNames[if (k == cmd.from) cmd.to else k] = v }
            s.undo += { t.notNullNames.clear(); t.notNullNames.putAll(names) }
        }
        // what is stored as an expression and reads the column follows it: CHECK constraints, index expressions and predicates, generated columns, policies
        fun rw(e: Expr): Expr = try { ExprRewrite.renameColumn(e, cmd.from, cmd.to, t.name) } catch (x: IllegalStateException) { throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "renaming a column used in this kind of expression is not supported yet") }
        val oldExclusions = t.exclusions.map { Triple(it, it.elements, it.where) }
        t.exclusions.forEach { ex -> ex.elements = ex.elements.map { e -> val ne = rw(e.expr); ExclusionElement(ne, e.op, Deparse.expr(ne)) }; ex.where = ex.where?.let(::rw) }
        val oldChecks = t.checks.map { it to it.expr }
        t.checks.forEach { it.expr = rw(it.expr) }
        val oldKeys = t.constraints.map { Triple(it, it.keyExprs, it.where) }
        t.constraints.forEach { c -> c.keyExprs = c.keyExprs?.map(::rw); c.where = c.where?.let(::rw) }
        val afterRename = t.columns
        t.columns = afterRename.map { c -> if (c.generated != null) c.copy(generated = rw(c.generated!!)) else c }
        val oldPolicies = t.policies.filter { cmd.from in it.columns }.map { p -> arrayOf<Any?>(p, p.using, p.check, p.usingText, p.checkText, p.relations, p.calls, p.columns) }
        for (p in t.policies.filter { cmd.from in it.columns }) policyExprs(t, p, p.using?.let(::rw), p.check?.let(::rw))
        s.publications.renameColumn(t, cmd.from, cmd.to, ::rw)
        s.undo += {
            oldExclusions.forEach { (x, e, w) -> x.elements = e; x.where = w }; oldChecks.forEach { (c, e) -> c.expr = e }; oldKeys.forEach { (c, k, w) -> c.keyExprs = k; c.where = w }
            for (o in oldPolicies) { val p = o[0] as Policy; p.using = o[1] as Expr?; p.check = o[2] as Expr?; p.usingText = o[3] as String?; p.checkText = o[4] as String?; @Suppress("UNCHECKED_CAST") run { p.relations = o[5] as Set<Relation>; p.calls = o[6] as List<Pair<QName, Int>>; p.columns = o[7] as Set<String> } }
        }
        // views and materialized views that read the table keep using the name they were created with
        fun follow(aliases: HashMap<Relation, Map<String, String>>) {
            val prior = aliases[t]; val m = HashMap(prior ?: emptyMap()); val original = m.remove(cmd.from) ?: cmd.from; m[cmd.to] = original
            aliases[t] = m; s.undo += { if (prior == null) aliases.remove(t) else aliases[t] = prior }
        }
        for (v in db.viewsReading(t)) follow(v.columnAliases)
        for (m in db.allTables()) if (m.matviewQuery != null && t in m.matviewDeps) follow(m.matviewColumnAliases)
    }
}
