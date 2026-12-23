// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * The privilege checks of a session: who may read, write, create, alter and drop what. Everything here is a no-op for a superuser (one lookup per check), and for every session when
 * `-Dlethe.privileges=off` is set, which restores the behaviour before privileges were enforced.
 */
internal class Enforcement(private val s: EngineSession) {
    private val db get() = s.db

    /** Owners of views whose stored query is being planned: their rights apply there, not the caller's. */
    val viewRoles = ArrayList<String>()
    @Volatile var off: Boolean = System.getProperty("lethe.privileges") == "off"
    /** The statement being run, for the column-level privilege check (which columns it names). */
    @Volatile var statement: S? = null

    /** The role whose privileges count now. */
    fun role(): String = viewRoles.lastOrNull() ?: s.currentUserName()
    fun active(): Boolean = !off && !db.isSuper(role())

    private fun ownerOf(h: AclHolder) = h.owner.ifEmpty { "postgres" }
    private fun inherits(role: String, owner: String) = owner == role || owner in db.inheritedRoles(role)

    fun denied(noun: String, name: String): Nothing = throw PgException("42501", "permission denied for $noun $name")
    fun mustOwn(noun: String, name: String): Nothing = throw PgException("42501", "must be owner of $noun $name")

    private fun nounOf(rel: Relation) = when (rel) { is View -> "view"; is Table -> if (rel.matviewQuery != null) "materialized view" else "table"; else -> "table" }

    // ---- relations ----------------------------------------------------------------------------------------------------------------------

    /** The columns of [rel] that the running statement names; null when it uses `*` (every column). */
    private fun usedColumns(rel: Relation): Set<String>? {
        val stmt = statement ?: return null
        val names = HashSet<String>(); var star = false
        AstWalk.visit(stmt) { n, _ -> when (n) { is Expr.ColumnRef -> names += n.name; is com.sunbeamforce.lethe.sql.SelectItem.Star, is Expr.FieldStar -> star = true; else -> {} } }
        if (star) return null
        return rel.columns.map { it.name }.filter { it in names }.toSet()
    }

    /** Reading [rel]: SELECT on it, or on every column the statement names. */
    fun requireRead(rel: Relation) {
        if (!active()) return
        if ((rel is VirtualRelation || rel is RegistryBackedRelation) && rel.schema == "pg_catalog" && rel.name in SUPERUSER_RELATIONS) denied(if (rel.name == "pg_shadow") "view" else "table", rel.name)
        val h = rel as? AclHolder ?: return
        val r = role(); val owner = ownerOf(h)
        if (s.grants.holds(r, 'r', owner, h.acl, 'r')) return
        val who = db.inheritedRoles(r)
        val cols = ((h as? Table)?.columnAcls ?: (h as? View)?.columnAcls).orEmpty().filter { (_, acl) -> Acls.allows(acl, who, 'r') }.keys
        if (cols.isEmpty()) denied(nounOf(rel), rel.name)
        val need = usedColumns(rel) ?: rel.columns.map { it.name }.toSet()
        if (need.any { it !in cols }) denied(nounOf(rel), rel.name)
    }

    /** Writing [rel] (`a` INSERT, `w` UPDATE, `d` DELETE, `D` TRUNCATE, `x` REFERENCES, `t` TRIGGER): the privilege on the table or, for `a`, `w` and `x`, on each of [columns]. */
    fun requireWrite(rel: Relation, letter: Char, columns: Collection<String>? = null) {
        (rel as? Table)?.takeIf { it.foreignServer != null }?.let { s.foreignTables.noHandler(it) }
        if (!active()) return
        val h = rel as? AclHolder ?: return
        val r = role(); val owner = ownerOf(h)
        if (s.grants.holds(r, 'r', owner, h.acl, letter)) return
        if (columns != null && columns.isNotEmpty() && letter in "awx") {
            val who = db.inheritedRoles(r)
            val map = (h as? Table)?.columnAcls ?: (h as? View)?.columnAcls
            if (map != null && columns.all { c -> Acls.allows(map[c] ?: emptyList(), who, letter) }) return
        }
        denied(nounOf(rel), rel.name)
    }

    /** UPDATE, DELETE and INSERT ... RETURNING read the columns they mention: SELECT on those columns (or the table). */
    fun requireReadColumns(rel: Relation, mentioned: Set<String>) {
        (rel as? Table)?.takeIf { it.foreignServer != null }?.let { s.foreignTables.noHandler(it) }
        if (!active() || mentioned.isEmpty()) return
        val h = rel as? AclHolder ?: return
        val r = role(); val owner = ownerOf(h)
        if (s.grants.holds(r, 'r', owner, h.acl, 'r')) return
        val who = db.inheritedRoles(r)
        val map = ((h as? Table)?.columnAcls ?: (h as? View)?.columnAcls).orEmpty()
        if (mentioned.all { c -> Acls.allows(map[c] ?: emptyList(), who, 'r') }) return
        denied(nounOf(rel), rel.name)
    }

    fun columnsMentioned(rel: Relation, vararg parts: Any?): Set<String> {
        val names = HashSet<String>()
        for (p in parts) when (p) { null -> {}; is Expr -> AstWalk.visit(p) { n, _ -> if (n is Expr.ColumnRef) names += n.name }; is List<*> -> p.forEach { x -> if (x != null) AstWalk.visit(x) { n, _ -> if (n is Expr.ColumnRef) names += n.name } }; else -> AstWalk.visit(p) { n, _ -> if (n is Expr.ColumnRef) names += n.name } }
        return rel.columns.map { it.name }.filter { it in names }.toSet()
    }

    /** Owning [h] (or being a member of its owner) is what ALTER, DROP, COMMENT and the like need. */
    fun requireOwner(h: AclHolder, noun: String, name: String) {
        if (!active()) return
        if (!inherits(role(), ownerOf(h))) mustOwn(noun, name)
    }

    fun requireOwnerOfRelation(rel: Relation) { val h = rel as? AclHolder ?: return; requireOwner(h, nounOf(rel), rel.name) }

    // ---- schemas ------------------------------------------------------------------------------------------------------------------------

    /** USAGE (`U`) or CREATE (`C`) on [schema]. A session's own temporary schema and the system schemas need nothing. */
    fun requireSchema(schema: String, letter: Char) {
        if (!active() || isTempSchema(schema)) return
        if (!db.hasSchema(schema) || schema == "pg_catalog" || schema == "information_schema") return
        if (!s.grants.holds(role(), 'n', db.schemaOwner(schema), db.schemaAcls[schema], letter)) denied("schema", schema)
    }

    /** COPY to or from a server file or program needs the matching predefined role. */
    fun requireCopyTarget(target: String, from: Boolean) {
        if (!active()) return
        val who = db.inheritedRoles(role())
        if (target == "PROGRAM") { if ("pg_execute_server_program" !in who) throw PgException("42501", "permission denied to COPY to or from an external program").withDetail("Only roles with privileges of the \"pg_execute_server_program\" role may COPY to or from an external program.").also { it.hint = "Anyone can COPY to stdout or from stdin. psql's \\copy command also works for anyone." } }
        else if (target == "FILE") { val r = if (from) "pg_read_server_files" else "pg_write_server_files"; if (r !in who) throw PgException("42501", "permission denied to COPY ${if (from) "from" else "to"} a file").withDetail("Only roles with privileges of the \"$r\" role may COPY ${if (from) "from" else "to"} a file.").also { it.hint = "Anyone can COPY to stdout or from stdin. psql's \\copy command also works for anyone." } }
    }

    /** Creating a temporary object needs TEMP on the database. */
    fun requireTemp(schema: String) {
        if (active() && !s.grants.holds(role(), 'd', "postgres", db.databaseAcls[s.databaseName], 'T')) denied("schema", schema)
    }

    /** SET of a superuser-only parameter, and ALTER SYSTEM, need the privilege `GRANT SET | ALTER SYSTEM ON PARAMETER` gives. */
    fun requireSettable(name: String, context: String, system: Boolean) {
        if (!active()) return
        val acl = db.parameterAcls[name.lowercase()] ?: emptyList()
        val who = db.inheritedRoles(role())
        if (if (system) !Acls.allows(acl, who, 'A') else context.startsWith("superuser") && !Acls.allows(acl, who, 's')) throw PgException("42501", "permission denied to set parameter \"$name\"")
    }

    /** Parameters only superusers and `pg_read_all_settings` may read. */
    fun mayExamine(name: String): Boolean = !active() || name.lowercase() !in RESTRICTED_SETTINGS || "pg_read_all_settings" in db.inheritedRoles(role())
    fun requireExamine(name: String) { if (!mayExamine(name)) throw PgException("42501", "permission denied to examine \"$name\"").withDetail("Only roles with privileges of the \"pg_read_all_settings\" role may examine this parameter.") }

    /** Built-in functions that only a superuser may call (unless EXECUTE was granted, which Lethe does not track for built-ins). */
    fun requireBuiltin(name: String) { if (active() && name in RESTRICTED_FUNCTIONS) denied("function", name) }

    /** May this role see what the session [target] is doing (its own, a member's, or with `pg_read_all_stats`)? */
    fun maySeeActivity(target: EngineSession): Boolean = !active() || target.sessionUserName() in db.inheritedRoles(role()) || "pg_read_all_stats" in db.inheritedRoles(role())

    companion object {
        val TRUSTED_EXTENSIONS = setOf("btree_gin", "btree_gist", "citext", "cube", "dict_int", "fuzzystrmatch", "hstore", "intarray", "isn", "lo", "ltree", "pgcrypto", "pg_trgm", "seg", "tablefunc", "tcn", "tsm_system_rows", "tsm_system_time", "unaccent", "uuid-ossp")
        val SUPERUSER_RELATIONS = setOf("pg_authid", "pg_shadow", "pg_user_mapping", "pg_subscription", "pg_largeobject")
        val RESTRICTED_SETTINGS = setOf("config_file", "data_directory", "dynamic_library_path", "external_pid_file", "hba_file", "ident_file", "jit_provider", "krb_server_keyfile", "log_directory", "log_filename", "output_plugin_libraries", "primary_conninfo",
            "session_preload_libraries", "shared_preload_libraries", "ssl_ciphers", "ssl_dh_params_file", "ssl_ecdh_curve", "ssl_max_protocol_version", "ssl_min_protocol_version", "ssl_passphrase_command", "unix_socket_directories")
        val RESTRICTED_FUNCTIONS = setOf("lo_export", "lo_import", "pg_backup_start", "pg_backup_stop", "pg_config", "pg_create_restore_point", "pg_current_logfile", "pg_get_backend_memory_contexts", "pg_get_shmem_allocations", "pg_hba_file_rules",
            "pg_ident_file_mappings", "pg_log_backend_memory_contexts", "pg_log_standby_snapshot", "pg_ls_archive_statusdir", "pg_ls_dir", "pg_ls_logdir", "pg_ls_logicalmapdir", "pg_ls_logicalsnapdir", "pg_ls_replslotdir", "pg_ls_tmpdir", "pg_ls_waldir",
            "pg_promote", "pg_read_binary_file", "pg_read_file", "pg_reload_conf", "pg_rotate_logfile", "pg_show_all_file_settings", "pg_stat_file", "pg_stat_reset", "pg_stat_reset_shared", "pg_stat_reset_single_function_counters",
            "pg_stat_reset_single_table_counters", "pg_stat_reset_slru", "pg_stat_reset_subscription_stats", "pg_stat_reset_replication_slot", "pg_switch_wal", "pg_wal_replay_pause", "pg_wal_replay_resume")
    }

    /** The search path skips a schema the role has no USAGE on (and a superuser skips nothing). */
    fun canUse(schema: String): Boolean = !active() || isTempSchema(schema) || schema == "pg_catalog" || schema == "information_schema" || !db.hasSchema(schema) || s.grants.holds(role(), 'n', db.schemaOwner(schema), db.schemaAcls[schema], 'U')

    // ---- sequences and functions ------------------------------------------------------------------------------------------------------------

    fun requireSequence(q: Sequence, name: String, vararg letters: Char) {
        if (!active()) return
        if (letters.none { s.grants.holds(role(), 'S', ownerOf(q), q.acl, it) }) denied("sequence", name)
    }

    /** Runs [body] (a call of [fn]): EXECUTE is needed, and a SECURITY DEFINER function runs as its owner. */
    fun <T> invoke(fn: UserFunction, body: () -> T): T {
        if (active() && !s.grants.holds(role(), 'f', ownerOf(fn), fn.acl, 'X')) denied(if (fn.procedure) "procedure" else "function", fn.name)
        if (!fn.securityDefiner && fn.config.isEmpty()) return body()
        if (fn.securityDefiner) s.definerRoles.add(ownerOf(fn))
        val saved = fn.config.map { (n, _) -> n to s.settings[n] }
        for ((n, v) in fn.config) s.applyFunctionSetting(n, v)
        try { return body() } finally {
            for ((n, old) in saved.reversed()) s.applyFunctionSetting(n, old)
            if (fn.securityDefiner) s.definerRoles.removeAt(s.definerRoles.size - 1)
        }
    }

    /** Runs [body] with the rights of the view's owner (the stored query of a view reads its tables as the view's owner). */
    fun <T> asViewOwner(v: View, body: () -> T): T {
        if (v.securityInvoker) return body()
        viewRoles.add(ownerOf(v))
        try { return body() } finally { viewRoles.removeAt(viewRoles.size - 1) }
    }

    // ---- statements ---------------------------------------------------------------------------------------------------------------------

    private fun tableNamed(n: QName, ifExists: Boolean = false): Relation? = try { s.relationOf(n) } catch (e: PgException) { if (ifExists || e.sqlState == "42P01" || e.sqlState == "3F000" || e.sqlState == "42P06") null else throw e }

    private fun ownerOfRelation(n: QName, ifExists: Boolean = true) { tableNamed(n, ifExists)?.let { requireOwnerOfRelation(it) } }

    private fun sequenceNamed(n: QName): Pair<String, Sequence>? { val sch = try { s.schemaOf(n) } catch (e: PgException) { return null }; return db.sequence(sch, n.name)?.let { sch to it } }

    /** Statement-level checks that do not need the planner: ownership for DDL, the right to create, role statements. */
    fun before(stmt: S) {
        statement = stmt
        if (!active()) return
        when (stmt) {
            is S.AlterTable -> ownerOfRelation(stmt.table)
            is S.DropTable -> stmt.names.forEach { ownerOfRelation(it) }
            is S.DropView -> stmt.names.forEach { ownerOfRelation(it) }
            is S.DropSequence -> stmt.names.forEach { n -> sequenceNamed(n)?.second?.let { requireOwner(it, "sequence", n.name) } }
            is S.AlterSequence -> sequenceNamed(stmt.name)?.second?.let { requireOwner(it, "sequence", stmt.name.name) }
            is S.RenameRelation -> if (stmt.sequence) sequenceNamed(stmt.name)?.second?.let { requireOwner(it, "sequence", stmt.name.name) } else { val sch = try { s.schemaOf(stmt.name) } catch (e: PgException) { null }; db.allTables().firstOrNull { t -> t.schema == sch && (t.constraints.any { it.name == stmt.name.name } || t.plainIndexes.containsKey(stmt.name.name)) }?.let { requireOwner(it, "index", stmt.name.name) } }
            is S.RenameAny -> ownerOfRelation(stmt.name)
            is S.Comment -> commentChecks(stmt)
            is S.SetSchema -> ownerOfRelation(stmt.name)
            is S.RefreshMatView -> ownerOfRelation(stmt.name)
            is S.CreateIndex -> { tableNamed(stmt.table, true)?.let { t -> requireOwnerOfRelation(t); requireSchema(t.schema, 'C') } }
            is S.DropIndex -> stmt.names.forEach { n -> val sch = try { s.schemaOf(n) } catch (e: PgException) { null }; db.allTables().firstOrNull { t -> t.schema == sch && (t.constraints.any { it.name == n.name } || t.plainIndexes.containsKey(n.name)) }?.let { requireOwner(it, "index", n.name) } }
            is S.Truncate -> stmt.tables.forEach { n -> tableNamed(n, true)?.let { requireWrite(it, 'D') } }
            is S.CreateTrigger -> tableNamed(stmt.table, true)?.let { requireWrite(it, 't') }
            is S.DropTrigger -> ownerOfRelation(stmt.table)
            is S.CreatePolicy -> ownerOfRelation(stmt.table)
            is S.AlterPolicy -> ownerOfRelation(stmt.table)
            is S.DropPolicy -> ownerOfRelation(stmt.table)
            is S.RenamePolicy -> ownerOfRelation(stmt.table)
            is S.DropSchema -> stmt.names.forEach { n -> if (db.hasSchema(n) && !inherits(role(), db.schemaOwner(n))) mustOwn("schema", n) }
            is S.CreateSchema -> if (!s.grants.holds(role(), 'd', "postgres", db.databaseAcls[s.databaseName], 'C')) denied("database", s.databaseName)
            is S.DropFunction -> stmt.targets.forEach { (n, _) -> val sch = try { s.schemaOf(n) } catch (e: PgException) { null }; if (sch != null) db.functionsNamed(sch, n.name).firstOrNull()?.let { requireOwner(it, if (it.procedure) "procedure" else "function", n.name) } }
            is S.DropType -> stmt.names.forEach { n -> typeHolder(n)?.let { requireOwner(it, "type", n.name) } }
            is S.AlterEnum -> typeHolder(stmt.name)?.let { requireOwner(it, "type", stmt.name.name) }
            is S.AlterDomain -> typeHolder(stmt.name)?.let { requireOwner(it, "type", stmt.name.name) }
            is S.CreateRole -> requireRoleAttribute("createrole", "permission denied to create role")
            is S.AlterRole -> alterRoleChecks(stmt)
            is S.RenameRole -> { val me = role(); val mine = db.roleAttrs[me] ?: RoleAttrs(); if (db.isSuper(stmt.name) || !mine.createRole || db.memberships.none { it.role == stmt.name && it.member in db.inheritedRoles(me) + me && it.admin }) throw PgException("42501", "permission denied to rename role") }
            is S.DropRole -> requireRoleAttribute("createrole", "permission denied to drop role")
            is S.CreateDatabase, is S.DropDatabase -> requireRoleAttribute("createdb", "permission denied to ${if (stmt is S.CreateDatabase) "create" else "drop"} database")
            is S.CreateExtension -> {
                val trusted = stmt.name in TRUSTED_EXTENSIONS
                if (!(trusted && s.grants.holds(role(), 'd', "postgres", db.databaseAcls[s.databaseName], 'C')))
                    throw PgException("42501", "permission denied to create extension \"${stmt.name}\"").also { it.hint = if (trusted) "Must have CREATE privilege on current database to create this extension." else "Must be superuser to create this extension." }
            }
            is S.AlterOwner -> alterOwnerChecks(stmt)
            is S.RenameSchema -> if (db.hasSchema(stmt.name)) {
                if (!inherits(role(), db.schemaOwner(stmt.name))) mustOwn("schema", stmt.name)
                if (!s.grants.holds(role(), 'd', "postgres", db.databaseAcls[s.databaseName], 'C')) denied("database", s.databaseName)
            }
            is S.AlterFunction -> functionOf(stmt.name, stmt.args)?.let { requireOwner(it, if (it.procedure) "procedure" else "function", stmt.name.name) }
            is S.RenameFunction -> functionOf(stmt.name, stmt.args)?.let { requireOwner(it, if (it.procedure) "procedure" else "function", stmt.name.name) }
            is S.Utility -> when (stmt.kind) {
                "REINDEX TABLE", "CLUSTER" -> stmt.tables.forEach { ownerOfRelation(it) }
                "REINDEX INDEX" -> stmt.tables.forEach { n -> val sch = try { s.schemaOf(n) } catch (e: PgException) { null }; db.allTables().firstOrNull { t -> t.schema == sch && (t.constraints.any { it.name == n.name } || t.plainIndexes.containsKey(n.name)) }?.let { requireOwner(it, "index", n.name) } }
                "REINDEX SCHEMA" -> stmt.name?.let { n -> if (db.hasSchema(n) && !inherits(role(), db.schemaOwner(n))) mustOwn("schema", n) }
                "REINDEX DATABASE", "REINDEX SYSTEM" -> if (stmt.name == null || stmt.name == s.databaseName) mustOwn("database", s.databaseName)
                else -> {}
            }
            else -> {}
        }
    }

    private fun commentChecks(st: S.Comment) {
        val type = st.objectType.removePrefix("OBJECT_")
        fun qn(parts: List<String>) = QName(if (parts.size >= 2) parts[parts.size - 2] else null, parts.last())
        when (type) {
            "TABLE", "VIEW", "MATVIEW", "COLUMN" -> { val parts = if (type == "COLUMN") st.names.dropLast(1) else st.names; if (parts.isNotEmpty()) ownerOfRelation(qn(parts)) }
            "SEQUENCE" -> sequenceNamed(qn(st.names))?.second?.let { requireOwner(it, "sequence", st.names.last()) }
            "FUNCTION", "PROCEDURE" -> functionOf(qn(st.names), st.args)?.let { requireOwner(it, if (it.procedure) "procedure" else "function", st.names.last()) }
            "TYPE", "DOMAIN" -> typeHolder(qn(st.names))?.let { requireOwner(it, "type", st.names.last()) }
            "SCHEMA" -> st.names.firstOrNull()?.let { n -> if (db.hasSchema(n) && !inherits(role(), db.schemaOwner(n))) mustOwn("schema", n) }
            else -> {}
        }
    }

    private fun functionOf(n: QName, args: List<com.sunbeamforce.lethe.sql.TypeRef>?): UserFunction? = try { s.extras.functionFor(n, args, null) } catch (e: PgException) { null }

    private fun typeHolder(n: QName): AclHolder? {
        val sch = n.schema ?: s.searchPath().firstOrNull { p -> db.enumTypeIn(p, n.name) != null || db.domainIn(p, n.name) != null } ?: return null
        return (db.enumTypeIn(sch, n.name) ?: db.domainIn(sch, n.name)) as? AclHolder
    }

    /** ALTER ROLE: a superuser may do anything; CREATEROLE with the ADMIN option on the target may change what the caller itself holds; others change nothing but themselves (and no attributes). */
    private fun alterRoleChecks(st: S.AlterRole) {
        val me = role(); val mine = db.roleAttrs[me] ?: RoleAttrs(); val o = st.options
        fun denied(): Nothing = throw PgException("42501", "permission denied to alter role")
        if (db.isSuper(st.name) && !db.isSuper(me)) denied()
        val changesPrivileged = (o.superuser != null) || (o.createDb != null && !mine.createDb) || (o.replication != null && !mine.replication) || (o.bypassRls != null && !mine.bypassRls)
        val changesAny = o.superuser != null || o.createDb != null || o.createRole != null || o.inherit != null || o.login != null || o.replication != null || o.bypassRls != null || o.validUntil != null || o.connectionLimit != null
        if (!changesAny && st.name == me) return          // a role may change its own password and settings
        if (!mine.createRole || changesPrivileged) denied()
        if (st.name != me && db.memberships.none { it.role == st.name && it.member in db.inheritedRoles(me) + me && it.admin }) denied()
    }

    private fun requireRoleAttribute(attr: String, message: String) {
        val a = db.roleAttrs[role()] ?: RoleAttrs()
        val ok = when (attr) { "createrole" -> a.createRole; "createdb" -> a.createDb; else -> false }
        if (!ok) throw PgException("42501", message)
    }

    private fun alterOwnerChecks(st: S.AlterOwner) {
        val target = when (st.kind) {
            "TABLE", "MATVIEW", "VIEW", "SEQUENCE", "INDEX" -> { val n = st.name; (tableNamed(n, true) as? AclHolder)?.let { it to nounOfName(it, n.name) } ?: sequenceNamed(n)?.second?.let { it to "sequence" } }
            "SCHEMA" -> if (db.hasSchema(st.name.name)) { if (!inherits(role(), db.schemaOwner(st.name.name))) mustOwn("schema", st.name.name); null } else null
            "FUNCTION", "PROCEDURE" -> { val sch = try { s.schemaOf(st.name) } catch (e: PgException) { null }; sch?.let { db.functionsNamed(it, st.name.name).firstOrNull() }?.let { it to "function" } }
            "TYPE", "DOMAIN" -> typeHolder(st.name)?.let { it to "type" }
            else -> null
        }
        if (target != null) requireOwner(target.first, target.second, st.name.name)
        val newOwner = when (st.newOwner) { "\$current_user" -> s.currentUserName(); "\$session_user" -> s.sessionUserName(); else -> st.newOwner }
        if (db.roles.contains(newOwner) && newOwner !in db.settableRoles(role())) throw PgException("42501", "must be able to SET ROLE \"$newOwner\"")
    }
    private fun nounOfName(h: AclHolder, name: String) = when (h) { is View -> "view"; is Table -> if (h.matviewQuery != null) "materialized view" else "table"; else -> "table" }
}
