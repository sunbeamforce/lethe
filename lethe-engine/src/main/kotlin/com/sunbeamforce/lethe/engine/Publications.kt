// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S
import java.util.concurrent.CopyOnWriteArrayList

private val SYSTEM_COLUMNS = setOf("tableoid", "xmin", "cmin", "xmax", "cmax", "ctid")

/** The volatility letters (`i`, `s`, `v`) of the built-in functions of each name, from the server's own `pg_proc`. */
internal object BuiltinVolatility {
    private val byName: Map<Pair<String, Int>, Set<Char>> by lazy {
        val major = PostgresVersion.default.major
        val columns = RegistryTypes.columns("pg_proc", major).map { it.name }
        val name = columns.indexOf("proname")
        val volatility = columns.indexOf("provolatile")
        val kind = columns.indexOf("prokind")
        val arguments = columns.indexOf("pronargs")
        val out = HashMap<Pair<String, Int>, MutableSet<Char>>()
        for (row in RegistryTypes.rows("pg_proc", major)) {
            val letters = out.getOrPut((row[name] as String) to (row[arguments] as Number).toInt()) { HashSet() }
            // an aggregate or a window function is never allowed, whatever its volatility
            letters += if (row[kind] == "a" || row[kind] == "w") 'a' else row[volatility].toString().single()
        }
        out
    }

    /** The letters for [name] with [arguments] arguments, or null when no built-in function has it. 'a' stands for an aggregate. */
    fun of(name: String, arguments: Int): Set<Char>? = byName[name to arguments]
}

/**
 * A publication: which tables a subscriber would receive and which operations it would see (plan M10 W10, stage P1).
 * Lethe has no logical decoding, so a publication is catalog state and the rule that a published table needs a replica
 * identity before it is updated or deleted from.
 */
internal class Publication(
    var name: String,
    override var owner: String,
    val allTables: Boolean,
) : AclHolder {
    override var acl: List<AclEntry>? = null
    var insert = true
    var update = true
    var delete = true
    var truncate = true
    var viaRoot = false

    /** `publish_generated_columns = stored` (PostgreSQL 18 and later). */
    var storedGenerated = false

    /** The tables named, and the children of those named without ONLY. */
    val tables = CopyOnWriteArrayList<Table>()
    val schemas = CopyOnWriteArrayList<String>()

    /** The row filter and column list of the tables that have one. */
    val specs = java.util.concurrent.ConcurrentHashMap<Table, RelSpec>()
}

/** A row filter (with its text and the columns it reads) and a column list of one table of a publication. */
internal class RelSpec(val filter: Expr?, val columns: List<String>?) {
    /** The names of the columns the row filter reads. */
    val filterColumns: Set<String> by lazy {
        val read = LinkedHashSet<String>()
        AstWalk.visit(filter) { node, _ -> if (node is Expr.ColumnRef) read += node.name }
        read
    }

    /** Whether the filter or the column list uses [column]. */
    fun uses(column: String) = column in filterColumns || columns?.contains(column) == true
}

internal class PublicationStore {
    private val all = CopyOnWriteArrayList<Publication>()

    fun all(): List<Publication> = all.toList()
    fun named(name: String) = all.firstOrNull { it.name == name }
    fun add(publication: Publication) { all += publication }
    fun remove(publication: Publication) { all -= publication }
}

/** The statements about publications and the questions the catalogs and DML ask about them. */
internal class Publications(private val s: EngineSession) {
    private val db get() = s.db
    private val store get() = db.publications

    // ---- what can be published and who is in a publication ----------------------------------------------------------------

    /** Why [table] cannot be published, or null. */
    private fun unpublishable(table: Table): String? = when {
        table.matviewQuery != null -> "materialized views"
        table.foreignServer != null -> "foreign tables"
        isTempSchema(table.schema) -> "temporary tables"
        table.unlogged -> "unlogged tables"
        else -> null
    }

    fun publishable(table: Table) = unpublishable(table) == null && table.schema != "pg_catalog"

    /** The tables [publication] covers, as the server lists them in `pg_publication_tables`. */
    fun listed(publication: Publication): List<Table> {
        val covered = LinkedHashSet<Table>()
        for (table in db.allTables()) {
            if (!publishable(table)) continue
            val named = publication.tables.any { it === table } || table.schema in publication.schemas
            if (publication.allTables || named) covered += table
        }
        val out = LinkedHashSet<Table>()
        for (table in covered) {
            if (table.partitionParent != null && publication.viaRoot) {
                out += root(table)
            } else if (table.partitionKey != null) {
                if (publication.viaRoot) out += table else leaves(table).forEach { out += it }
            } else {
                out += table
            }
        }
        // a partitioned table that is covered contributes its leaves; a leaf listed only through its parent is covered above
        return out.filter { publishable(it) }.sortedWith(compareBy({ it.schema }, { it.name }))
    }

    private fun leaves(table: Table): List<Table> =
        if (table.partitionKey == null) listOf(table) else table.partitions.flatMap { leaves(it.table) }

    private fun root(table: Table): Table {
        var current = table
        while (true) current = current.partitionParent ?: return current
    }

    /** The publications that publish [table]. */
    fun publicationsOf(table: Table): List<Publication> {
        if (!publishable(table)) return emptyList()
        val chain = generateSequence(table) { it.partitionParent }.toList()
        return store.all().filter { publication ->
            publication.allTables || chain.any { member ->
                publication.tables.any { it === member } || member.schema in publication.schemas
            }
        }
    }

    /** The row filter and column list [publication] has for [table], or for the root it is published through. */
    fun specOf(publication: Publication, table: Table): RelSpec? {
        var current: Table? = table
        while (current != null) {
            publication.specs[current]?.let { return it }
            current = current.partitionParent
        }
        return null
    }

    /** The columns that identify a row of [table]: the key of its replica identity. */
    private fun identityColumns(table: Table): Set<String> = when (table.replicaIdentity) {
        'f' -> table.columns.map { it.name }.toSet()
        'n' -> emptySet()
        'i' -> table.constraints.firstOrNull { it.name == table.replicaIndex }?.columns.orEmpty().map { table.columns[it].name }.toSet()
        else -> table.constraints.firstOrNull { it.primary }?.columns.orEmpty().map { table.columns[it].name }.toSet()
    }

    /** UPDATE and DELETE of a published table need a replica identity (plan item 1). */
    fun requireReplicaIdentity(table: Table, update: Boolean) {
        if (store.all().isEmpty()) return
        val publishing = publicationsOf(table).filter { if (update) it.update else it.delete }
        if (publishing.isEmpty()) return
        val verb = if (update) "update table \"${table.name}\"" else "delete from table \"${table.name}\""
        val key = identityColumns(table)
        for (publication in publishing) {
            val spec = specOf(publication, table) ?: continue
            if (spec.filter != null && !key.containsAll(spec.filterColumns)) {
                throw PgException("42P10", "cannot $verb")
                    .withDetail("Column used in the publication WHERE expression is not part of the replica identity.")
            }
            val listed = spec.columns
            if (listed != null && !listed.containsAll(key)) {
                throw PgException("42P10", "cannot $verb")
                    .withDetail("Column list used by the publication does not cover the replica identity.")
            }
        }
        val identified = when (table.replicaIdentity) {
            'f', 'i' -> true
            'n' -> false
            else -> table.constraints.any { it.primary }
        }
        if (identified) return
        val message = if (update) "cannot update table \"${table.name}\" because it does not have a replica identity " +
            "and publishes updates" else "cannot delete from table \"${table.name}\" because it does not have a " +
            "replica identity and publishes deletes"
        val hint = if (update) "To enable updating the table, set REPLICA IDENTITY using ALTER TABLE."
        else "To enable deleting from the table, set REPLICA IDENTITY using ALTER TABLE."
        throw PgException("55000", message).also { it.hint = hint }
    }

    /** DROP TABLE and DROP SCHEMA take the table out of every publication (the publication stays). */
    fun forget(table: Table) {
        for (publication in store.all()) {
            if (publication.tables.any { it === table }) {
                val spec = publication.specs.remove(table)
                publication.tables.removeAll { it === table }
                s.undo += {
                    publication.tables += table
                    spec?.let { publication.specs[table] = it }
                }
            }
        }
    }

    // ---- permissions --------------------------------------------------------------------------------------------------

    private fun publicationNamed(name: String) = store.named(name)
        ?: throw PgException(SqlState.UNDEFINED_OBJECT, "publication \"$name\" does not exist")

    private fun requireCreate() {
        if (!s.enforce.active()) return
        if (!s.grants.holds(s.enforce.role(), 'd', "postgres", db.databaseAcls[s.databaseName], 'C')) {
            s.enforce.denied("database", s.databaseName)
        }
    }

    private fun requireSuper(message: String) {
        if (s.enforce.active() && !db.isSuper(s.enforce.role())) throw PgException("42501", message)
    }

    // ---- items --------------------------------------------------------------------------------------------------------

    private class Resolved(
        val tables: List<Table>,
        val schemas: List<String>,
        val specs: Map<Table, RelSpec> = emptyMap(),
    )

    private fun resolve(items: List<S.PublicationItem>, forDrop: Boolean = false): Resolved {
        val tables = ArrayList<Table>()
        val schemas = ArrayList<String>()
        val specs = java.util.IdentityHashMap<Table, RelSpec>()
        for (item in items) {
            when (item.kind) {
                "TABLE" -> {
                    val table = tableOf(item.table ?: continue)
                    if (!forDrop) s.enforce.requireOwnerOfRelation(table)
                    if (forDrop && item.filter != null) {
                        throw PgException("42601", "cannot use a WHERE clause when removing a table from a publication")
                    }
                    if (forDrop && item.columns != null) {
                        throw PgException("42601", "column list must not be specified in ALTER PUBLICATION ... DROP")
                    }
                    val spec = if (item.filtered) specOf(table, item) else null
                    val seen = tables.any { it === table }
                    if (seen && (spec != null || specs[table] != null)) {
                        val columns = spec?.filter == null && specs[table]?.filter == null
                        throw PgException("42710", "conflicting or redundant ${if (columns) "column lists" else "WHERE clauses"} " +
                            "for table \"${table.name}\"")
                    }
                    val members = if (item.descend && table.partitionKey == null) table.inheritanceTree() else listOf(table)
                    for (member in members) {
                        if (tables.none { it === member }) tables += member
                        if (spec != null) specs[member] = spec
                    }
                }
                else -> {
                    val schema = if (item.kind == "SCHEMA") item.schema.orEmpty() else currentSchema()
                    if (!db.hasSchema(schema)) {
                        throw PgException("3F000", "schema \"$schema\" does not exist")
                    }
                    if (schema == "pg_catalog" || schema == "pg_toast") {
                        throw PgException("22023", "cannot add schema \"$schema\" to publication")
                            .withDetail("This operation is not supported for system schemas.")
                    }
                    if (schema !in schemas) schemas += schema
                }
            }
        }
        return Resolved(tables, schemas, specs)
    }

    /** The row filter and column list written for [table], checked as the server checks them. */
    private fun specOf(table: Table, item: S.PublicationItem): RelSpec {
        val columns = item.columns?.let { names -> checkedColumns(table, names) }
        val filter = item.filter ?: return RelSpec(null, columns)
        s.ddl.analysePolicy(table, filter, "PUBLICATION WHERE")
        checkFilter(filter)
        return RelSpec(filter, columns)
    }

    /** The text of a row filter as `pg_get_expr` shows it. */
    fun filterText(table: Table, spec: RelSpec): String? {
        val filter = spec.filter ?: return null
        return ViewDeparser(s, false).forRelation(table, filter) ?: Deparse.expr(filter)
    }

    /** The publications whose row filter or column list for [table] uses [column]. */
    private fun usersOf(table: Table, column: String): List<Publication> =
        store.all().filter { publication -> publication.specs[table]?.uses(column) == true }

    /** ALTER TABLE ... DROP COLUMN: refused while a publication uses the column, unless CASCADE takes the table out of them. */
    fun dropColumn(table: Table, column: String, cascade: Boolean) {
        val users = usersOf(table, column)
        if (users.isEmpty()) return
        val lines = users.map { "publication of table ${table.name} in publication ${it.name}" }
        if (!cascade) {
            throw PgException("2BP01", "cannot drop column $column of table ${table.name} because other objects depend on it")
                .withDetail(lines.joinToString("\n") { "$it depends on column $column of table ${table.name}" })
                .also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
        }
        for (publication in users) {
            val spec = publication.specs.remove(table)
            publication.tables.removeAll { it === table }
            s.undo += {
                publication.tables += table
                spec?.let { publication.specs[table] = it }
            }
        }
        if (lines.size == 1) {
            notice("NOTICE", "00000", "drop cascades to ${lines.single()}")
        } else {
            s.notices += PgNotice("NOTICE", "00000", "drop cascades to ${lines.size} other objects", lines.joinToString("\n") { "drop cascades to $it" })
        }
    }

    /** A column used by a row filter or column list keeps its type. */
    fun requireColumnFree(table: Table, column: String) {
        val user = usersOf(table, column).firstOrNull() ?: return
        throw PgException("0A000", "cannot alter type of a column used by a publication WHERE clause")
            .withDetail("publication of table ${table.name} in publication ${user.name} depends on column \"$column\"")
    }

    /** RENAME COLUMN: the filters and lists follow the new name. */
    fun renameColumn(table: Table, from: String, to: String, rewrite: (Expr) -> Expr) {
        for (publication in usersOf(table, from)) {
            val before = publication.specs[table] ?: continue
            val after = RelSpec(before.filter?.let(rewrite), before.columns?.map { if (it == from) to else it })
            publication.specs[table] = after
            s.undo += { publication.specs[table] = before }
        }
    }

    private fun checkedColumns(table: Table, names: List<String>): List<String> {
        val seen = HashSet<String>()
        for (name in names) {
            val column = table.columns.firstOrNull { it.name == name }
            if (column == null) {
                if (name in SYSTEM_COLUMNS) {
                    throw PgException("42P10", "cannot use system column \"$name\" in publication column list")
                }
                throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$name\" of relation \"${table.name}\" does not exist")
            }
            if (!seen.add(name)) throw PgException("42710", "duplicate column \"$name\" in publication column list")
            if (column.generated != null && s.engine.version.major < 18) {
                throw PgException("42P10", "cannot use generated column \"$name\" in publication column list")
            }
        }
        return table.columns.map { it.name }.filter { it in seen }
    }

    /** A row filter may use columns, constants and immutable built-in functions only. */
    private fun checkFilter(filter: Expr) {
        var mutable = false
        var invalid = false
        AstWalk.visit(filter) { node, inSub ->
            when {
                inSub || node is Expr.SubQuery -> invalid = true
                node is Expr.Call -> when (volatility(node)) {
                    'u' -> invalid = true
                    'i' -> {}
                    else -> mutable = true
                }
                node is Expr.Param || node is Expr.WholeRow || node is Expr.FieldStar -> invalid = true
            }
        }
        if (invalid) {
            throw PgException("0A000", "invalid publication WHERE expression").withDetail(
                "Only columns, constants, built-in operators, built-in data types, built-in collations, and immutable " +
                    "built-in functions are allowed.",
            )
        }
        if (mutable) {
            throw PgException("0A000", "invalid publication WHERE expression")
                .withDetail("User-defined or built-in mutable functions are not allowed.")
        }
    }

    /** i, s or v for a built-in function (the least stable overload counts), u for one the user defined or an aggregate. */
    private fun volatility(call: Expr.Call): Char {
        if (call.over != null || call.star || call.distinct) return 'u'
        if (db.functionsNamed(call.name.schema ?: "public", call.name.name).isNotEmpty()) return 'u'
        val kinds = BuiltinVolatility.of(call.name.name, call.args.size) ?: return 'u'
        if ('a' in kinds) return 'u'
        return if ('v' in kinds) 'v' else if ('s' in kinds) 's' else 'i'
    }

    private fun currentSchema(): String = s.searchPath().firstOrNull()
        ?: throw PgException("3F000", "no schema has been selected")

    private fun tableOf(name: QName): Table {
        val schema = s.schemaOf(name)
        db.table(schema, name.name)?.let { table ->
            unpublishable(table)?.let { throw cannotAdd(name.name, it) }
            return table
        }
        if (db.view(schema, name.name) != null) throw cannotAdd(name.name, "views")
        if (db.sequence(schema, name.name) != null) throw cannotAdd(name.name, "sequences")
        val system = s.relationOf(name)
        throw cannotAdd(system.name, if (system.schema == "information_schema") "views" else "system tables")
    }

    private fun cannotAdd(name: String, what: String) = PgException("22023", "cannot add relation \"$name\" to publication")
        .withDetail("This operation is not supported for $what.")

    // ---- options ------------------------------------------------------------------------------------------------------

    private fun applyOptions(publication: Publication, options: List<S.PublicationOption>) {
        var publishSeen = false
        var rootSeen = false
        var generatedSeen = false
        for (option in options) {
            when (option.name) {
                "publish" -> {
                    if (publishSeen) throw PgException("42601", "conflicting or redundant options")
                    publishSeen = true
                    val value = option.value ?: throw PgException("42601", "publish requires a parameter")
                    val words = value.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    for (word in words) {
                        if (word !in setOf("insert", "update", "delete", "truncate")) {
                            throw PgException("42601", "unrecognized value for publication option \"publish\": \"$word\"")
                        }
                    }
                    publication.insert = "insert" in words
                    publication.update = "update" in words
                    publication.delete = "delete" in words
                    publication.truncate = "truncate" in words
                }
                "publish_via_partition_root" -> {
                    if (rootSeen) throw PgException("42601", "conflicting or redundant options")
                    rootSeen = true
                    publication.viaRoot = booleanOf(option)
                }
                "publish_generated_columns" -> {
                    if (s.engine.version.major < 18) throw unknownOption(option)
                    if (generatedSeen) throw PgException("42601", "conflicting or redundant options")
                    generatedSeen = true
                    val value = option.value.orEmpty()
                    if (value != "none" && value != "stored") {
                        throw PgException("42601", "invalid value for publication parameter \"publish_generated_columns\": \"$value\"")
                            .withDetail("Valid values are \"none\" and \"stored\".")
                    }
                    publication.storedGenerated = value == "stored"
                }
                else -> throw unknownOption(option)
            }
        }
    }

    private fun unknownOption(option: S.PublicationOption) =
        PgException("42601", "unrecognized publication parameter: \"${option.name}\"")

    private fun booleanOf(option: S.PublicationOption): Boolean {
        val value = option.value ?: return true
        return when (value.lowercase()) {
            "true", "on", "yes", "1", "t", "y" -> true
            "false", "off", "no", "0", "f", "n" -> false
            else -> throw PgException("42601", "${option.name} requires a Boolean value")
        }
    }

    private fun notice(level: String, code: String, message: String, hint: String? = null) {
        s.notices += PgNotice(level, code, message, null, hint)
    }

    private fun walWarning() {
        if (s.settings["wal_level"] == "logical") return
        notice("WARNING", "01000", "\"wal_level\" is insufficient to publish logical changes",
            "Set \"wal_level\" to \"logical\" before creating subscriptions.")
    }

    // ---- statements ---------------------------------------------------------------------------------------------------

    fun create(st: S.CreatePublication): Result {
        requireCreate()
        if (st.allTables) requireSuper("must be superuser to create FOR ALL TABLES publication")
        if (st.items.any { it.kind != "TABLE" }) requireSuper("must be superuser to create FOR TABLES IN SCHEMA publication")
        if (store.named(st.name) != null) {
            throw PgException("42710", "publication \"${st.name}\" already exists")
        }
        val publication = Publication(st.name, s.currentUserName(), st.allTables)
        applyOptions(publication, st.options)
        val resolved = resolve(st.items)
        publication.tables += resolved.tables
        publication.schemas += resolved.schemas
        publication.specs.putAll(resolved.specs)
        store.add(publication)
        s.undo += { store.remove(publication) }
        walWarning()
        return Result.Command("CREATE PUBLICATION")
    }

    fun alter(st: S.AlterPublication): Result {
        val publication = publicationNamed(st.name)
        s.enforce.requireOwner(publication, "publication", publication.name)
        if (st.action == "OPTIONS") {
            val before = Snapshot(publication)
            applyOptions(publication, st.options)
            s.undo += { before.restore(publication) }
            return Result.Command("ALTER PUBLICATION")
        }
        if (publication.allTables) {
            val schemas = st.items.any { it.kind != "TABLE" }
            throw PgException("55000", "publication \"${publication.name}\" is defined as FOR ALL TABLES")
                .withDetail("${if (schemas) "Schemas" else "Tables"} cannot be added to or dropped from FOR ALL TABLES publications.")
        }
        if (st.items.any { it.kind != "TABLE" }) requireSuper("must be superuser to add or set schemas")
        val resolved = resolveForAlter(st)
        val before = Snapshot(publication)
        when (st.action) {
            "ADD" -> {
                for (table in resolved.tables) {
                    if (publication.tables.any { it === table }) {
                        throw PgException("42710", "relation \"${table.name}\" is already member of publication \"${publication.name}\"")
                    }
                }
                for (schema in resolved.schemas) {
                    if (schema in publication.schemas) {
                        throw PgException("42710", "schema \"$schema\" is already member of publication \"${publication.name}\"")
                    }
                }
                publication.tables += resolved.tables
                publication.schemas += resolved.schemas
                publication.specs.putAll(resolved.specs)
            }
            "DROP" -> {
                for (table in resolved.tables) {
                    if (publication.tables.none { it === table }) {
                        throw PgException("42704", "relation \"${table.name}\" is not part of the publication")
                    }
                }
                for (schema in resolved.schemas) {
                    if (schema !in publication.schemas) {
                        throw PgException("42704", "tables from schema \"$schema\" are not part of the publication")
                    }
                }
                publication.tables.removeAll { member -> resolved.tables.any { it === member } }
                resolved.tables.forEach { publication.specs.remove(it) }
                publication.schemas.removeAll(resolved.schemas.toSet())
            }
            else -> {
                publication.tables.clear()
                publication.schemas.clear()
                publication.specs.clear()
                publication.tables += resolved.tables
                publication.schemas += resolved.schemas
                publication.specs.putAll(resolved.specs)
            }
        }
        s.undo += { before.restore(publication) }
        return Result.Command("ALTER PUBLICATION")
    }

    /** ALTER ... DROP names tables that may no longer be publishable, so only existence is checked for them. */
    private fun resolveForAlter(st: S.AlterPublication): Resolved = resolve(st.items, st.action == "DROP")

    fun drop(st: S.DropPublication): Result {
        for (name in st.names) {
            val publication = store.named(name)
            if (publication == null) {
                if (!st.ifExists) throw PgException(SqlState.UNDEFINED_OBJECT, "publication \"$name\" does not exist")
                notice("NOTICE", "00000", "publication \"$name\" does not exist, skipping")
                continue
            }
            s.enforce.requireOwner(publication, "publication", name)
            store.remove(publication)
            s.undo += { store.add(publication) }
        }
        return Result.Command("DROP PUBLICATION")
    }

    fun rename(st: S.RenameAny): Result {
        val name = st.name.name
        val publication = store.named(name)
        if (publication == null) {
            if (st.ifExists) return Result.Command("ALTER PUBLICATION")
            publicationNamed(name)
            return Result.Command("ALTER PUBLICATION")
        }
        s.enforce.requireOwner(publication, "publication", name)
        if (store.named(st.to) != null) throw PgException("42710", "publication \"${st.to}\" already exists")
        publication.name = st.to
        s.undo += { publication.name = name }
        return Result.Command("ALTER PUBLICATION")
    }

    fun setOwner(st: S.AlterOwner): Result {
        val publication = publicationNamed(st.name.name)
        val owner = if (st.newOwner == "\$current_user") s.currentUserName() else st.newOwner
        if (owner != "postgres" && !db.roles.contains(owner)) {
            throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$owner\" does not exist")
        }
        s.enforce.requireOwner(publication, "publication", publication.name)
        val before = publication.owner
        publication.owner = owner
        s.undo += { publication.owner = before }
        return Result.Command("ALTER PUBLICATION")
    }

    fun requireForComment(name: String) {
        s.enforce.requireOwner(publicationNamed(name), "publication", name)
    }

    /** DROP OWNED BY: the publications of [roles] go. */
    fun dropOwnedBy(roles: List<String>) {
        for (publication in store.all().filter { it.owner.ifEmpty { "postgres" } in roles }) {
            store.remove(publication)
            s.undo += { store.add(publication) }
        }
    }

    private class Snapshot(publication: Publication) {
        private val tables = publication.tables.toList()
        private val schemas = publication.schemas.toList()
        private val specs = HashMap(publication.specs)
        private val flags = booleanArrayOf(
            publication.insert, publication.update, publication.delete, publication.truncate, publication.viaRoot,
            publication.storedGenerated,
        )

        fun restore(publication: Publication) {
            publication.specs.clear(); publication.specs.putAll(specs)
            publication.tables.clear(); publication.tables += tables
            publication.schemas.clear(); publication.schemas += schemas
            publication.insert = flags[0]; publication.update = flags[1]; publication.delete = flags[2]
            publication.truncate = flags[3]; publication.viaRoot = flags[4]; publication.storedGenerated = flags[5]
        }
    }
}
