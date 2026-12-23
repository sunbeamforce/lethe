// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/** Extensions, roles and privileges, CREATE TABLE AS and materialized views. */
internal class Extras(private val s: EngineSession, private val ddl: Ddl) {
    companion object {
        /** The extensions `CREATE EXTENSION` accepts: name to (default version, one-line description), for `pg_available_extensions`. */
        private val availableBefore18: Map<String, Pair<String, String>> = mapOf(
            "uuid-ossp" to ("1.1" to "generate universally unique identifiers (UUIDs)"), "unaccent" to ("1.1" to "text search dictionary that removes accents"), "pgcrypto" to ("1.3" to "cryptographic functions"), "plpgsql" to ("1.0" to "PL/pgSQL procedural language"),
            "btree_gin" to ("1.3" to "support for indexing common datatypes in GIN"), "btree_gist" to ("1.7" to "support for indexing common datatypes in GiST"), "hstore" to ("1.8" to "data type for storing sets of (key, value) pairs"), "ltree" to ("1.2" to "data type for hierarchical tree-like structures"), "tablefunc" to ("1.0" to "functions that manipulate whole tables, including crosstab"), "citext" to ("1.6" to "data type for case-insensitive character strings"),
            "pg_trgm" to ("1.6" to "text similarity measurement and index searching based on trigrams"), "pg_stat_statements" to ("1.10" to "track planning and execution statistics of all SQL statements executed"))
        /** The versions `pg_available_extension_versions` lists besides the default one, for the extensions that keep their older install scripts. */
        private val olderVersions = mapOf("btree_gist" to listOf("1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "1.8", "1.9"), "citext" to listOf("1.4", "1.5", "1.6", "1.7", "1.8"), "pg_trgm" to listOf("1.3", "1.4", "1.5", "1.6"))

        /** Every version of [name] that can be installed: its history up to the default version of this profile, or just the default. */
        fun versionsOf(name: String, default: String): List<String> =
            olderVersions[name]?.filter { it.split('.').let { p -> p[0].toInt() * 1000 + p[1].toInt() } <= default.split('.').let { p -> p[0].toInt() * 1000 + p[1].toInt() } } ?: listOf(default)

        /** What each extension installs by default; PostgreSQL 18 ships newer versions of btree_gist and citext. */
        private fun ltreeVersion() = if (PostgresVersion.default.major >= 17) "1.3" else "1.2"
        val available: Map<String, Pair<String, String>> get() = availableDeclared.let { m -> m.mapValues { (n, v) -> (ExtensionRows.version(n, PostgresVersion.default.major) ?: v.first) to v.second } }
        private val availableDeclared: Map<String, Pair<String, String>> get() = availableBefore18.let { m -> m + ("ltree" to (ltreeVersion() to m.getValue("ltree").second)) }.let { m ->
            if (PostgresVersion.default.major < 18) m
            else m + listOf("btree_gist" to (if (PostgresVersion.default.major >= 19) "1.9" else "1.8"), "citext" to "1.8").associate { (n, v) -> n to (v to m.getValue(n).second) } }
    }

    private val db get() = s.db

    // ---- extensions ---------------------------------------------------------------------------------------------------------------------

    /** Extensions whose SQL surface Lethe has (or that only add index support), with the version Postgres 16 installs. */
    private val supported: Map<String, String> get() = supportedDeclared.mapValues { (n, v) -> ExtensionRows.version(n, PostgresVersion.default.major) ?: v }
    private val supportedDeclared: Map<String, String> get() = supportedBefore18.let { it + ("ltree" to ltreeVersion()) }.let { m -> if (PostgresVersion.default.major < 18) m else m + mapOf("btree_gist" to (if (PostgresVersion.default.major >= 19) "1.9" else "1.8"), "citext" to "1.8") }
    private val supportedBefore18 = mapOf("uuid-ossp" to "1.1", "pgcrypto" to "1.3", "plpgsql" to "1.0", "btree_gin" to "1.3", "btree_gist" to "1.7", "citext" to "1.6", "hstore" to "1.8", "ltree" to "1.2", "tablefunc" to "1.0", "pg_trgm" to "1.6", "unaccent" to "1.1", "pg_stat_statements" to "1.10")
    private val known = setOf("citext", "hstore", "ltree", "postgis", "vector", "pg_cron", "timescaledb", "unaccent", "fuzzystrmatch", "tablefunc", "intarray", "cube", "earthdistance", "pgcrypto", "isn", "lo", "xml2", "postgres_fdw", "file_fdw", "dblink", "pg_buffercache", "pgstattuple", "bloom", "amcheck", "pg_prewarm", "pg_visibility", "seg", "tsm_system_rows", "tsm_system_time", "sslinfo", "uuid-ossp")

    fun createExtension(st: S.CreateExtension): Result {
        val version = supported[st.name]
        if (version == null) {
            if (st.name in known) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "extension \"${st.name}\" is not supported by Lethe yet")
            throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "extension \"${st.name}\" is not available").withDetail("Could not open extension control file \"${st.name}.control\": No such file or directory.").also { it.hint = "The extension must first be installed on the system where PostgreSQL is running." }
        }
        if (db.extensions.containsKey(st.name)) {
            if (st.ifNotExists) return Result.Command("CREATE EXTENSION")
            throw PgException("42710", "extension \"${st.name}\" already exists")
        }
        db.extensions[st.name] = version
        val reserved = if (ExtensionRows.known(st.name)) db.reserveOids(ExtensionRows.span(st.name)).also { db.extensionBases[st.name] = it } else null
        s.undo += { db.extensions.remove(st.name); if (reserved != null) db.extensionBases.remove(st.name) }
        return Result.Command("CREATE EXTENSION")
    }

    /** The types extensions create; dropping one of them needs the columns of that type gone first. */
    private val extensionTypes = mapOf("citext" to Citext, "hstore" to Hstore, "ltree" to LtreeType)

    fun dropExtension(st: S.DropExtension): Result {
        for (n in st.names) {
            if (!db.extensions.containsKey(n)) { if (st.ifExists) continue; throw PgException(SqlState.UNDEFINED_OBJECT, "extension \"$n\" does not exist") }
            if (n == "plpgsql") throw PgException("2BP01", "cannot drop extension plpgsql because it is required by the database system")
            if (n in extensionTypes && st.cascade) {
                for (t in db.allTables()) for (c in t.columns.filter { it.type === extensionTypes.getValue(n) }.map { it.name }) ddl.dropColumn(t, S.AlterCommand.DropColumn(c, false, true))
            }
            if (n in extensionTypes) db.allTables().firstOrNull { t -> t.columns.any { it.type === extensionTypes.getValue(n) } }?.let { t ->
                throw PgException("2BP01", "cannot drop extension $n because other objects depend on it").withDetail("column ${t.columns.first { it.type === extensionTypes.getValue(n) }.name} of table ${t.name} depends on type $n").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." } }
            val v = db.extensions.remove(n)!!; val b = db.extensionBases.remove(n); s.undo += { db.extensions[n] = v; if (b != null) db.extensionBases[n] = b }
        }
        return Result.Command("DROP EXTENSION")
    }

    // ---- schemas -------------------------------------------------------------------------------------------------------------------

    fun createSchema(st: S.CreateSchema): Result {
        st.authorization?.let { if (!roleExists(it)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$it\" does not exist") }
        if (st.name.startsWith("pg_")) throw PgException("42939", "unacceptable schema name \"${st.name}\"").withDetail("The prefix \"pg_\" is reserved for system schemas.")
        if (db.hasSchema(st.name)) { if (st.ifNotExists) return Result.Command("CREATE SCHEMA"); throw PgException("42P06", "schema \"${st.name}\" already exists") }
        db.addSchemaIfMissing(st.name); s.undo += { db.removeSchema(st.name) }
        st.authorization?.let { a -> db.schemaOwners[st.name] = roleNamed(a) }
        return Result.Command("CREATE SCHEMA")
    }

    fun dropSchema(st: S.DropSchema): Result {
        for (n in st.names) {
            if (!db.hasSchema(n)) { if (st.ifExists) continue; throw PgException("3F000", "schema \"$n\" does not exist") }
            if (n == "pg_catalog" || n == "information_schema") throw PgException("2BP01", "cannot drop schema $n because it is required by the database system")
            val tables = db.allTables().filter { it.schema == n }; val views = db.allViews().filter { it.schema == n }
            val seqs = db.allSequences().filter { it.first == n }; val enums = db.allEnums().filter { it.schema == n }; val domains = db.allDomains().filter { it.schema == n }
            val fns = db.allFunctions().filter { it.schema == n }
            val colls = db.allCollations().filter { it.schema == n }; val stats = db.allStatistics().filter { it.schema == n }
            val contents = tables.size + views.size + seqs.size + enums.size + domains.size + fns.size + colls.size + stats.size
            if (contents > 0 && !st.cascade) {
                val first = tables.firstOrNull()?.let { "table $n.${it.name}" } ?: views.firstOrNull()?.let { "view $n.${it.name}" } ?: seqs.firstOrNull()?.let { "sequence $n.${it.second.name}" } ?: colls.firstOrNull()?.let { "collation $n.${it.name}" } ?: stats.firstOrNull()?.let { "statistics object $n.${it.name}" } ?: enums.firstOrNull()?.let { "type $n.${it.name}" } ?: domains.firstOrNull()?.let { "type $n.${it.name}" } ?: "function $n.${fns.first().name}()"
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop schema $n because other objects depend on it").withDetail("$first depends on schema $n").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            }
            for (v in views) ddl.dropView(S.DropView(listOf(QName(n, v.name)), true, true))
            for (t in tables.filter { it.matviewQuery != null }) if (db.table(n, t.name) === t) {
                dropMatView(S.DropView(listOf(QName(n, t.name)), true, true, true))
            }
            for (t in tables.filter { it.matviewQuery == null }) if (db.table(n, t.name) === t) {
                ddl.dropTable(S.DropTable(listOf(QName(n, t.name)), true, true, t.foreignServer != null))
            }
            for ((_, q) in seqs) if (db.sequence(n, q.name) === q) { db.dropSequence(n, q.name); s.undo += { db.addSequence(n, q) } }
            for (e in enums) { db.dropEnum(e); s.undo += { db.addEnum(e) } }
            for (d in domains) { db.dropDomain(d); s.undo += { db.addDomain(d) } }
            for (f in fns) { db.removeFunction(f); s.undo += { db.addFunction(f) } }
            for (c in colls) { db.removeCollation(c); s.undo += { db.addCollation(c) } }
            for (o in stats) { db.removeStatistics(o); s.undo += { db.addStatistics(o) } }
            db.removeSchema(n); s.undo += { db.addSchemaIfMissing(n) }
        }
        return Result.Command("DROP SCHEMA")
    }

    fun setSchema(st: S.SetSchema): Result {
        val tag = "ALTER ${st.kind}"
        if (st.kind == "EXTENSION") {
            if (!db.extensions.containsKey(st.name.name)) throw PgException("42704", "extension \"${st.name.name}\" does not exist")
            if (!db.hasSchema(s.schemaFor(st.newSchema))) throw PgException("3F000", "schema \"${st.newSchema}\" does not exist")
            if (st.name.name == "plpgsql") throw PgException("0A000", "extension \"plpgsql\" does not support SET SCHEMA")          // not relocatable
            return Result.Command(tag)          // the extension's objects stay where they are in Lethe: only its catalog entry would move
        }
        val rel = try { s.relationOf(st.name) } catch (e: PgException) { if (st.ifExists) return Result.Command(tag) else throw e }
        val target = s.schemaFor(st.newSchema)
        if (target == "pg_temp") throw PgException("0A000", "cannot move objects into or out of temporary schemas")
        if (!db.hasSchema(target)) throw PgException("3F000", "schema \"${st.newSchema}\" does not exist")
        if (rel.schema != target && (isTempSchema(rel.schema) || isTempSchema(target))) throw PgException("0A000", "cannot move objects into or out of temporary schemas")
        if (rel.schema == target) return Result.Command(tag)
        if (db.table(target, rel.name) != null || db.view(target, rel.name) != null || db.sequence(target, rel.name) != null) throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${rel.name}\" already exists in schema \"${st.newSchema}\"")
        when (rel) {
            is Table -> { val old = rel.schema; db.dropTable(rel); rel.schema = target; db.addTable(rel); s.undo += { db.dropTable(rel); rel.schema = old; db.addTable(rel) } }
            is View -> { val old = rel.schema; db.dropView(rel); rel.schema = target; db.addView(rel); s.undo += { db.dropView(rel); rel.schema = old; db.addView(rel) } }
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "ALTER ${st.kind} ... SET SCHEMA is only supported for tables and views yet")
        }
        return Result.Command(tag)
    }

    // ---- roles and privileges -----------------------------------------------------------------------------------------------------------

    private fun roleExists(n: String) = n.equals("public", true) || n == s.userName || n == "postgres" || db.roles.contains(n)

    private fun reservedName(n: String) {
        if (n.equals("public", true) || n.equals("none", true)) throw PgException("42939", "role name \"$n\" is reserved")
        if (n.startsWith("pg_")) throw PgException("42939", "role name \"$n\" is reserved").withDetail("Role names starting with \"pg_\" are reserved.")
    }

    /** The options of CREATE and ALTER ROLE that are not plain flags, checked and turned into what is stored. */
    private fun applyOptions(base: RoleAttrs, name: String, o: S.RoleOptions): RoleAttrs {
        o.connectionLimit?.let { if (it < -1) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid connection limit: $it") }
        val until: Any? = if (o.validUntil != null) (try { Timestamptz.parse(o.validUntil!!, s.session) } catch (e: PgException) { if (e.sqlState == "0A000") throw PgException("22007", "invalid input syntax for type timestamp with time zone: \"${o.validUntil}\"") else throw e }) else base.validUntil
        val password = if (o.passwordWritten) o.password?.let { Passwords.store(it, name, s.settings["password_encryption"] ?: "scram-sha-256") } else base.password
        return base.with(o).copy(validUntil = until, password = password)
    }

    private fun memberOf(role: String, member: String, admin: Boolean) {
        val creator = s.currentUserName(); val grantor = if (db.isSuper(creator)) "postgres" else creator
        val m = Membership(role, member, grantor, admin, db.roleAttrs[member]?.inherit ?: true, true); db.memberships.add(m); s.undo += { db.memberships.remove(m) }
    }

    fun createRole(st: S.CreateRole): Result {
        if (roleExists(st.name) && !st.name.equals("public", true) && !st.name.equals("none", true)) throw PgException("42710", "role \"${st.name}\" already exists")
        reservedName(st.name)
        for (r in st.options.inRoles + st.options.members + st.options.admins) if (!roleExists(r)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$r\" does not exist")
        val attrs = applyOptions(RoleAttrs(login = st.kind == "USER"), st.name, st.options)
        db.roles += st.name; db.roleAttrs[st.name] = attrs; s.undo += { db.roles.remove(st.name); db.roleAttrs.remove(st.name) }
        val creator = s.currentUserName()
        if (!db.isSuper(creator)) memberOf(st.name, creator, true).also { }          // a CREATEROLE role administers the roles it makes
        for (r in st.options.inRoles) if (db.roles.contains(r)) memberOf(r, st.name, false)
        for (m in st.options.members) if (db.roles.contains(m)) memberOf(st.name, m, false)
        for (m in st.options.admins) if (db.roles.contains(m)) memberOf(st.name, m, true)
        return Result.Command("CREATE ROLE")
    }

    fun alterRole(st: S.AlterRole): Result {
        if (st.name in Database.PREDEFINED_ROLES && st.members == 0) throw PgException("42939", "role name \"${st.name}\" is reserved").withDetail("Cannot alter reserved roles.")
        if (st.members != 0) {          // ALTER GROUP g ADD | DROP USER u
            if (!db.roles.contains(st.name)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"${st.name}\" does not exist")
            for (u in st.options.members) {
                if (!roleExists(u)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$u\" does not exist")
                if (st.members > 0) { if (db.memberships.none { it.role == st.name && it.member == u }) memberOf(st.name, u, false) }
                else { val gone = db.memberships.filter { it.role == st.name && it.member == u }; db.memberships.removeAll(gone.toSet()); s.undo += { db.memberships.addAll(gone) } }
            }
            return Result.Command("ALTER ROLE")
        }
        if (!db.roles.contains(st.name)) { if (st.name == s.userName || st.name == "postgres") return Result.Command("ALTER ROLE"); throw PgException(SqlState.UNDEFINED_OBJECT, "role \"${st.name}\" does not exist") }          // the bootstrap superuser stays one
        val before = db.roleAttrs[st.name] ?: RoleAttrs()
        db.roleAttrs[st.name] = applyOptions(before, st.name, st.options); s.undo += { db.roleAttrs[st.name] = before }
        return Result.Command("ALTER ROLE")
    }

    fun renameRole(st: S.RenameRole): Result {
        if (!db.roles.contains(st.name)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"${st.name}\" does not exist")
        if (st.name in Database.PREDEFINED_ROLES) throw PgException("42939", "role name \"${st.name}\" is reserved").withDetail("Cannot alter reserved roles.")
        if (st.name == s.currentUserName()) throw PgException("0A000", "current user cannot be renamed")
        if (st.name == s.sessionUserName()) throw PgException("0A000", "session user cannot be renamed")
        reservedName(st.to)
        if (roleExists(st.to)) throw PgException("42710", "role \"${st.to}\" already exists")
        db.renameRole(st.name, st.to); s.undo += { db.renameRole(st.to, st.name) }
        db.roleAttrs[st.to]?.let { a -> if (a.password?.startsWith("md5") == true) { db.roleAttrs[st.to] = a.copy(password = null) } }          // an md5 verifier depends on the name
        return Result.Command("ALTER ROLE")
    }

    /** Can the session switch to [name]? Superusers can be switched to freely; for any other role Lethe could not enforce what the server then enforces (privileges, policies), so it says so. */
    fun isSuperRole(name: String) = (name == s.userName && !db.roles.contains(name)) || name == "postgres" || db.roleAttrs[name]?.superuser == true          // a startup name that is no role is the bootstrap superuser

    fun dropRole(st: S.DropRole): Result {
        for (n in st.names) {
            if (n == "\$special") throw PgException(SqlState.INVALID_PARAMETER_VALUE, "cannot use special role specifier in DROP ROLE")
            if (n == s.currentUserName()) throw PgException("55006", "current user cannot be dropped")
            if (n == s.userName) throw PgException("55006", "session user cannot be dropped")
            if (!db.roles.contains(n)) { if (st.ifExists) continue; throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$n\" does not exist") }
            if (n in Database.PREDEFINED_ROLES) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop role $n because it is required by the database system")
            dependenciesOf(n).takeIf { it.isNotEmpty() }?.let { deps -> throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "role \"$n\" cannot be dropped because some objects depend on it").withDetail(deps.joinToString("\n")) }
            val gone = db.memberships.filter { it.role == n || it.member == n || it.grantor == n }; db.memberships.removeAll(gone.toSet())
            val attrs = db.roleAttrs.remove(n); db.roles.remove(n); s.undo += { db.memberships.addAll(gone) }; s.undo += { db.roles += n; attrs?.let { db.roleAttrs[n] = it } }
        }
        return Result.Command("DROP ROLE")
    }

    /** ALTER ROLE, GRANT, REVOKE and ALTER DEFAULT PRIVILEGES: checked for existing roles and tables, then accepted (nothing is enforced). */
    fun privileges(st: S.Privileges): Result {
        for (t in st.tables) s.relationOf(t)
        for (r in st.roles) if (!roleExists(r) && !(st.tag.endsWith("ROLE") && false)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$r\" does not exist")
        return Result.Command(st.tag.removeSuffix(" ROLE").let { if (st.tag == "ALTER ROLE") "ALTER ROLE" else it })
    }

    fun isRole(name: String) = roleExists(name)

    /** LOCK, REINDEX, CLUSTER, CHECKPOINT and CREATE TABLESPACE: the checks the server makes, then nothing (Lethe has no table-level lock conflicts, no physical indexes to rebuild and no server files). */
    fun utility(st: S.Utility): Result {
        val me = s.currentUserName()
        when {
            st.kind == "LOCK" -> {
                if (!s.inTransactionBlock()) throw PgException("25P01", "LOCK TABLE can only be used in transaction blocks")
                for (n in st.tables) {
                    val rel = s.relationOf(n)
                    if (rel is AclHolder && s.enforce.active()) {
                        val letters = when (st.mode) { 1 -> "rwdD"; 3 -> "awdD"; else -> "wdD" }
                        if (letters.none { s.grants.holds(s.enforce.role(), 'r', rel.owner.ifEmpty { "postgres" }, rel.acl, it) }) s.enforce.denied(if (rel is View) "view" else "table", rel.name)
                    }
                }
                val mode = LockMode.values()[(st.mode.coerceIn(1, 8)) - 1]
                for (n in st.tables) s.lockRelation(n, mode, st.nowait)
                return Result.Command("LOCK TABLE")
            }
            st.kind == "CHECKPOINT" -> {
                if (s.enforce.active() && "pg_checkpoint" !in db.inheritedRoles(s.enforce.role())) throw PgException("42501", "permission denied to execute CHECKPOINT command").withDetail("Only roles with privileges of the \"pg_checkpoint\" role may execute this command.")
                return Result.Command("CHECKPOINT")
            }
            st.kind == "CREATE TABLESPACE" -> {
                if (!db.isSuper(me)) throw PgException("42501", "permission denied to create tablespace \"${st.name}\"").also { it.hint = "Must be superuser to create a tablespace." }
                throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "CREATE TABLESPACE is not supported: there is no server file system in an in-memory test database")
            }
            st.kind == "CLUSTER" -> for (n in st.tables) { val t = s.tableOf(n); if (t.foreignServer != null) throw PgException("42809", "\"${t.name}\" is not a table or materialized view"); if (st.name == null) { if (t.clusteredOn == null) throw PgException(SqlState.UNDEFINED_OBJECT, "there is no previously clustered index for table \"${t.name}\"") } else if (t.plainIndexes.keys.none { it == st.name } && t.constraints.none { it.name == st.name }) throw PgException(SqlState.UNDEFINED_OBJECT, "index \"${st.name}\" for table \"${t.name}\" does not exist") }
            st.kind == "REINDEX TABLE" -> for (n in st.tables) {
                val t = s.tableOf(n)
                if (t.foreignServer != null) throw PgException("42809", "\"${t.name}\" is not a table or materialized view")
            }
            st.kind == "REINDEX INDEX" -> for (n in st.tables) { val sch = s.schemaOf(n); if (db.allTables().none { t -> t.schema == sch && (t.constraints.any { it.name == n.name } || t.plainIndexes.containsKey(n.name)) }) throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${n.name}\" does not exist") }
            st.kind == "REINDEX SCHEMA" -> if (!db.hasSchema(st.name!!)) throw PgException("3F000", "schema \"${st.name}\" does not exist")
            st.kind == "REINDEX DATABASE" || st.kind == "REINDEX SYSTEM" -> if (st.name != null && st.name != s.databaseName) throw PgException("0A000", "can only reindex the currently open database")
        }
        return Result.Command(if (st.kind.startsWith("REINDEX")) "REINDEX" else st.kind)
    }

    // ---- functions ------------------------------------------------------------------------------------------------------------------------

    /** The user function a written `name(argument types)` means. */
    internal fun functionFor(name: QName, args: List<com.sunbeamforce.lethe.sql.TypeRef>?, procedure: Boolean?): UserFunction {
        val schema = s.schemaOf(name)
        val cands = db.functionsNamed(schema, name.name)
        val resolved = args?.map { TypeSupport.unwrap(TypeSupport.resolve(it)) }
        val matches = if (resolved == null) cands else cands.filter { fn -> fn.inputParams.map { it.type.oid } == resolved.map { it.oid } }
        val what = if (procedure == true) "procedure" else "function"
        if (matches.isEmpty()) throw PgException(SqlState.UNDEFINED_FUNCTION, "$what ${name.name}(${resolved?.joinToString(",") { TypeSupport.display(it) } ?: ""}) does not exist")
        if (matches.size > 1) throw PgException("42725", "function name \"${name.name}\" is not unique").also { it.hint = "Specify the argument list to select the function unambiguously." }
        val fn = matches[0]
        if (procedure == true && !fn.procedure) throw PgException("42809", "${name.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }}) is not a procedure")
        if (procedure == false && fn.procedure) throw PgException("42809", "${name.name}(${fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }}) is not a function")
        return fn
    }

    fun alterFunction(st: S.AlterFunction): Result {
        val fn = functionFor(st.name, st.args, st.procedure)
        val sec = fn.securityDefiner; val vol = fn.volatility; val strict = fn.strict; val cfg = fn.config
        st.security?.let { fn.securityDefiner = it }; st.volatility?.let { fn.volatility = it }; st.strict?.let { fn.strict = it }
        var next = if (st.resetAll) emptyList() else fn.config
        for (c in st.config) {
            val n = c.name.lowercase()
            next = next.filter { it.first != n }
            if (c.value != null || c.fromCurrent) next = next + (n to (c.value ?: s.settings[n] ?: ""))
        }
        fn.config = next
        s.undo += { fn.securityDefiner = sec; fn.volatility = vol; fn.strict = strict; fn.config = cfg }
        return Result.Command(if (st.procedure) "ALTER PROCEDURE" else "ALTER FUNCTION")
    }

    fun renameSchema(st: S.RenameSchema): Result {
        if (!db.hasSchema(st.name)) throw PgException("3F000", "schema \"${st.name}\" does not exist")
        if (st.name == "public" || st.name == "pg_catalog" || st.name == "information_schema" || isTempSchema(st.name)) throw PgException("42501", "permission denied to rename schema \"${st.name}\"")
        if (st.to.startsWith("pg_")) throw PgException("42939", "unacceptable schema name \"${st.to}\"").withDetail("The prefix \"pg_\" is reserved for system schemas.")
        if (db.hasSchema(st.to)) throw PgException("42P06", "schema \"${st.to}\" already exists")
        db.renameSchema(st.name, st.to); s.undo += { db.renameSchema(st.to, st.name) }
        return Result.Command("ALTER SCHEMA")
    }

    fun renameFunction(st: S.RenameFunction): Result {
        val fn = functionFor(st.name, st.args, st.procedure)
        val sig = fn.inputParams.joinToString(",") { TypeSupport.display(it.type) }
        if (db.functionsNamed(fn.schema, st.to).any { it.signature == fn.signature }) throw PgException("42723", "function ${st.to}($sig) already exists in schema \"${fn.schema}\"")
        val old = fn.name
        db.removeFunction(fn); fn.name = st.to; db.addFunction(fn)
        s.undo += { db.removeFunction(fn); fn.name = old; db.addFunction(fn) }
        return Result.Command(if (st.procedure) "ALTER PROCEDURE" else "ALTER FUNCTION")
    }

    // ---- ownership ----------------------------------------------------------------------------------------------------------------------

    /** The role a statement names: `CURRENT_USER` and `SESSION_USER` resolve now; a name must exist. */
    private fun roleNamed(n: String): String = when (n) {
        "\$current_user" -> s.currentUserName(); "\$session_user" -> s.sessionUserName()
        else -> { if (!roleExists(n) || n.equals("public", true)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$n\" does not exist"); n }
    }

    fun alterOwner(st: S.AlterOwner): Result {
        val tag = "ALTER ${st.kind}"
        val newOwner by lazy { roleNamed(st.newOwner) }          // the object is looked up first, as the server does
        when (st.kind) {
            "TABLE", "MATVIEW", "VIEW", "SEQUENCE", "INDEX" -> {
                val schema = try { s.schemaOf(st.name) } catch (e: PgException) { if (st.ifExists) return Result.Command(tag) else throw e }
                val t = db.table(schema, st.name.name); val v = db.view(schema, st.name.name); val q = db.sequence(schema, st.name.name)
                if (st.kind == "INDEX" || (t == null && v == null && q == null && db.allTables().any { x -> x.schema == schema && (x.constraints.any { it.name == st.name.name } || x.plainIndexes.containsKey(st.name.name)) })) {          // an index follows its table
                    if (db.allTables().none { x -> x.schema == schema && (x.constraints.any { it.name == st.name.name } || x.plainIndexes.containsKey(st.name.name)) }) { if (st.ifExists) return Result.Command(tag); throw PgException(SqlState.UNDEFINED_TABLE, if (st.kind == "INDEX") "relation \"${st.name.name}\" does not exist" else "relation \"${st.name.name}\" does not exist") }
                    return Result.Command(tag)
                }
                if (t == null && v == null && q == null) { if (st.ifExists) return Result.Command(tag); throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${st.name.name}\" does not exist") }
                val actual = when { t != null && t.matviewQuery != null -> "MATVIEW"; t != null -> "TABLE"; v != null -> "VIEW"; else -> "SEQUENCE" }
                if (actual != st.kind && st.kind != "TABLE") throw PgException("42809", "\"${st.name.name}\" is not ${when (st.kind) { "TABLE" -> "a table"; "VIEW" -> "a view"; "MATVIEW" -> "a materialized view"; else -> "a sequence" }}")
                if (t != null) setOwner(t, newOwner) else if (v != null) setOwner(v, newOwner) else setOwner(q!!, newOwner)
            }
            "SCHEMA" -> {
                if (!db.hasSchema(st.name.name)) throw PgException("3F000", "schema \"${st.name.name}\" does not exist")
                setSchemaOwner(st.name.name, newOwner)
            }
            "FUNCTION", "PROCEDURE" -> {
                val schema = s.schemaOf(st.name)
                val cands = db.functionsNamed(schema, st.name.name)
                val resolved = st.args?.map { TypeSupport.unwrap(TypeSupport.resolve(it)) }
                val matches = if (resolved == null) cands else cands.filter { fn -> fn.inputParams.map { it.type.oid } == resolved.map { it.oid } }
                if (matches.isEmpty()) throw PgException(SqlState.UNDEFINED_FUNCTION, "${if (st.kind == "PROCEDURE") "procedure" else "function"} ${st.name.name}(${resolved?.joinToString(",") { TypeSupport.display(it) } ?: ""}) does not exist")
                if (matches.size > 1) throw PgException("42725", "function name \"${st.name.name}\" is not unique").also { it.hint = "Specify the argument list to select the function unambiguously." }
                retarget(matches[0], newOwner)
            }
            "TYPE", "DOMAIN" -> {
                val schema = st.name.schema ?: s.searchPath().firstOrNull { p -> db.enumTypeIn(p, st.name.name) != null || db.domainIn(p, st.name.name) != null } ?: "public"
                val e = db.enumTypeIn(schema, st.name.name); val d = db.domainIn(schema, st.name.name)
                if (e == null && d == null) throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${st.name.name}\" does not exist")
                if (e != null) retarget(e, newOwner) else retarget(d!!, newOwner)
            }
        }
        return Result.Command(tag)
    }

    /** Gives [h] to [new]: the entries of its access list that named the old owner name the new one (a change of owner moves the owner's own rights with it). */
    private fun retarget(h: AclHolder, new: String) {
        val old = h.owner; val oldAcl = h.acl
        h.owner = new; h.acl = oldAcl?.let { Acls.newOwner(it, old, new) }
        s.undo += { h.owner = old; h.acl = oldAcl }
    }
    private fun setOwner(t: Table, owner: String) {
        val old = t.owner
        retarget(t, owner)
        for ((c, a) in t.columnAcls.entries.map { it.key to it.value }) { t.columnAcls[c] = Acls.newOwner(a, old, owner); s.undo += { t.columnAcls[c] = a } }
        for (q in t.ownedSequences) retarget(q, owner)          // a serial or identity column's sequence follows its table
    }
    private fun setOwner(v: View, owner: String) { val old = v.owner; retarget(v, owner); for ((c, a) in v.columnAcls.entries.map { it.key to it.value }) { v.columnAcls[c] = Acls.newOwner(a, old, owner); s.undo += { v.columnAcls[c] = a } } }
    private fun setOwner(q: Sequence, owner: String) = retarget(q, owner)
    private fun setSchemaOwner(n: String, owner: String) {
        val old = db.schemaOwner(n); val oldAcl = db.schemaAcls[n]
        db.schemaOwners[n] = owner; if (oldAcl != null) db.schemaAcls[n] = Acls.newOwner(oldAcl, old, owner)
        s.undo += { db.schemaOwners[n] = old; if (oldAcl != null) db.schemaAcls[n] = oldAcl }
    }

    private fun ownerName(o: String) = o.ifEmpty { "postgres" }

    /** What [role] owns or is named by, in the order the server lists it when it refuses to drop the role. */
    fun dependenciesOf(role: String): List<String> {
        val out = ArrayList<Pair<Double, String>>()
        for (n in db.schemaNames()) if (db.schemaOwners[n] == role) out += (db.schemaStamp[n] ?: 0L).toDouble() to "owner of schema $n"
        for (t in db.allTables()) if (ownerName(t.owner) == role) out += db.oidOf(t).toDouble() to "owner of ${if (t.matviewQuery != null) "materialized view" else if (t.foreignServer != null) "foreign table" else "table"} ${qualified(t.schema, t.name)}"
        for (v in db.allViews()) if (ownerName(v.owner) == role) out += db.oidOf(v).toDouble() to "owner of view ${qualified(v.schema, v.name)}"
        val ownedBy = db.allTables().flatMap { t -> t.ownedSequences.map { it to t } }.toMap()
        for ((schema, q) in db.allSequences()) if (ownerName(q.owner) == role) out += (ownedBy[q]?.let { db.oidOf(it) - 0.5 } ?: db.oidOf(q).toDouble()) to "owner of sequence ${qualified(schema, q.name)}"
        for (f in db.allFunctions()) if (ownerName(f.owner) == role) out += db.oidOf(f).toDouble() to "owner of function ${qualified(f.schema, f.name)}(${f.inputParams.joinToString(",") { TypeSupport.display(it.type) }})"
        for (o in db.allOperators()) if (ownerName(o.owner) == role) out += db.oidOf(o).toDouble() to "owner of operator ${qualified(o.schema, o.name)}(${listOfNotNull(o.left, o.right).joinToString(",") { TypeSupport.display(it) }})"
        for (c in db.allCollations()) if (ownerName(c.owner) == role) out += db.oidOf(c).toDouble() to "owner of collation ${qualified(c.schema, c.name)}"
        for (p in db.publications.all()) if (ownerName(p.owner) == role) out += db.oidOf(p).toDouble() to "owner of publication ${p.name}"
        for (w in db.foreign.wrappers()) if (ownerName(w.owner) == role) out += db.oidOf(w).toDouble() to "owner of foreign-data wrapper ${w.name}"
        for (sv in db.foreign.servers()) if (ownerName(sv.owner) == role) out += db.oidOf(sv).toDouble() to "owner of server ${sv.name}"
        for (m in db.foreign.mappings()) if (m.user == role) out += db.oidOf(m).toDouble() to "owner of user mapping for ${m.user} on server ${m.server.name}"
        for (o in db.allStatistics()) if (ownerName(o.owner) == role) out += db.oidOf(o).toDouble() to "owner of statistics object ${qualified(o.schema, o.name)}"
        for (e in db.allEnums()) if (ownerName(e.owner) == role) out += db.oidOf(e).toDouble() to "owner of type ${qualified(e.schema, e.name)}"
        for (d in db.allDomains()) if (ownerName(d.owner) == role) out += db.oidOf(d).toDouble() to "owner of type ${qualified(d.schema, d.name)}"
        fun names(acl: List<AclEntry>?) = acl?.any { it.grantee == role || it.grantor == role } == true
        for (t in db.allTables()) if (ownerName(t.owner) != role && names(t.acl)) out += db.oidOf(t) + 0.25 to "privileges for ${if (t.matviewQuery != null) "materialized view" else "table"} ${qualified(t.schema, t.name)}"
        for (v in db.allViews()) if (ownerName(v.owner) != role && names(v.acl)) out += db.oidOf(v) + 0.25 to "privileges for view ${qualified(v.schema, v.name)}"
        for ((schema, q) in db.allSequences()) if (ownerName(q.owner) != role && names(q.acl)) out += db.oidOf(q) + 0.25 to "privileges for sequence ${qualified(schema, q.name)}"
        for (f in db.allFunctions()) if (ownerName(f.owner) != role && names(f.acl)) out += db.oidOf(f) + 0.25 to "privileges for function ${qualified(f.schema, f.name)}(${f.inputParams.joinToString(",") { TypeSupport.display(it.type) }})"
        for (e in db.allEnums()) if (ownerName(e.owner) != role && names(e.acl)) out += db.oidOf(e) + 0.25 to "privileges for type ${qualified(e.schema, e.name)}"
        for (d in db.allDomains()) if (ownerName(d.owner) != role && names(d.acl)) out += db.oidOf(d) + 0.25 to "privileges for type ${qualified(d.schema, d.name)}"
        for (n in db.schemaNames()) if (db.schemaOwners[n] != role && names(db.schemaAcls[n])) out += (db.schemaStamp[n] ?: 0L) + 0.25 to "privileges for schema $n"
        for (w in db.foreign.wrappers()) if (ownerName(w.owner) != role && names(w.acl)) out += db.oidOf(w) + 0.25 to "privileges for foreign-data wrapper ${w.name}"
        for (sv in db.foreign.servers()) if (ownerName(sv.owner) != role && names(sv.acl)) out += db.oidOf(sv) + 0.25 to "privileges for server ${sv.name}"
        for ((n, acl) in db.databaseAcls) if (names(acl)) out += 1.0 to "privileges for database $n"
        for (d in db.defaultAcls) if (d.role == role) out += db.oidOf(d) + 0.0 to "owner of default privileges on new ${when (d.kind) { 'r' -> "relations"; 'S' -> "sequences"; 'f' -> "functions"; 'T' -> "types"; else -> "schemas" }} belonging to role $role${d.schema?.let { " in schema $it" } ?: ""}"
        for (d in db.defaultAcls) if (d.role != role && names(d.acl)) out += db.oidOf(d) + 0.25 to "privileges for default privileges on new ${when (d.kind) { 'r' -> "relations"; 'S' -> "sequences"; 'f' -> "functions"; 'T' -> "types"; else -> "schemas" }} belonging to role ${d.role}${d.schema?.let { " in schema $it" } ?: ""}"
        for (tb in db.allTables()) for (p in tb.policies) if (role in p.roles) out += db.oidOf(p).toDouble() to "target of policy ${p.name} on table ${tb.name}"
        return out.sortedBy { it.first }.map { it.second }
    }
    private fun qualified(schema: String, name: String) = if (schema == "public" || schema in s.searchPath()) name else "$schema.$name"

    fun ownedBy(st: S.OwnedBy): Result {
        val roles = st.roles.map { r -> if (r == "public") throw PgException(SqlState.UNDEFINED_OBJECT, "role \"public\" does not exist") else roleNamed(r) }
        val newOwner = st.newOwner
        if (newOwner != null) {          // REASSIGN OWNED
            val to = roleNamed(newOwner)
            for (t in db.allTables()) if (ownerName(t.owner) in roles) setOwner(t, to)
            for (v in db.allViews()) if (ownerName(v.owner) in roles) setOwner(v, to)
            for ((_, q) in db.allSequences()) if (ownerName(q.owner) in roles) setOwner(q, to)
            for (f in db.allFunctions()) if (ownerName(f.owner) in roles) retarget(f, to)
            for (e in db.allEnums()) if (ownerName(e.owner) in roles) retarget(e, to)
            for (d in db.allDomains()) if (ownerName(d.owner) in roles) retarget(d, to)
            for (n in db.schemaNames()) if (db.schemaOwners[n] in roles) setSchemaOwner(n, to)
            for (p in db.publications.all()) if (ownerName(p.owner) in roles) retarget(p, to)
            for (w in db.foreign.wrappers()) if (ownerName(w.owner) in roles) retarget(w, to)
            for (sv in db.foreign.servers()) if (ownerName(sv.owner) in roles) retarget(sv, to)
            return Result.Command("REASSIGN OWNED")
        }
        for (n in db.schemaNames().filter { db.schemaOwners[it] in roles }) dropSchema(S.DropSchema(listOf(n), true, st.cascade))
        for (v in db.allViews().filter { ownerName(it.owner) in roles }) if (db.view(v.schema, v.name) === v) ddl.dropView(S.DropView(listOf(QName(v.schema, v.name)), true, st.cascade))
        for (t in db.allTables().filter { ownerName(it.owner) in roles }) if (db.table(t.schema, t.name) === t) { if (t.matviewQuery != null) dropMatView(S.DropView(listOf(QName(t.schema, t.name)), true, st.cascade, true)) else ddl.dropTable(S.DropTable(listOf(QName(t.schema, t.name)), true, st.cascade, t.foreignServer != null)) }
        for ((schema, q) in db.allSequences().filter { ownerName(it.second.owner) in roles }) if (db.sequence(schema, q.name) === q) { db.dropSequence(schema, q.name); s.undo += { db.addSequence(schema, q) } }
        for (f in db.allFunctions().filter { ownerName(it.owner) in roles }) { db.removeFunction(f); s.undo += { db.addFunction(f) } }
        for (e in db.allEnums().filter { ownerName(it.owner) in roles }) { db.dropEnum(e); s.undo += { db.addEnum(e) } }
        for (d in db.allDomains().filter { ownerName(it.owner) in roles }) { db.dropDomain(d); s.undo += { db.addDomain(d) } }
        fun strip(acl: List<AclEntry>?) = acl?.filter { it.grantee !in roles && it.grantor !in roles }
        s.foreignData.dropOwnedBy(roles, st.cascade)
        s.publications.dropOwnedBy(roles)
        val holders = db.allTables().map { it as AclHolder } + db.allViews() + db.allSequences().map { it.second } + db.allFunctions() +
            db.allEnums() + db.allDomains() + db.foreign.wrappers() + db.foreign.servers()
        for (h in holders) {
            val before = h.acl; if (before != null && strip(before) != before) { h.acl = strip(before); s.undo += { h.acl = before } }
            val map = (h as? Table)?.columnAcls ?: (h as? View)?.columnAcls
            if (map != null) for ((c, a) in map.entries.map { it.key to it.value }) { val x = strip(a)!!; if (x != a) { if (x.isEmpty()) map.remove(c) else map[c] = x; s.undo += { map[c] = a } } }
        }
        for (n in db.schemaNames()) db.schemaAcls[n]?.let { a -> val x = strip(a)!!; if (x != a) { db.schemaAcls[n] = x; s.undo += { db.schemaAcls[n] = a } } }
        for ((n, a) in db.databaseAcls.entries.map { it.key to it.value }) { val x = strip(a)!!; if (x != a) { db.databaseAcls[n] = x; s.undo += { db.databaseAcls[n] = a } } }
        for (d in db.defaultAcls.toList()) if (d.role in roles) { db.defaultAcls.remove(d); s.undo += { db.defaultAcls.add(d) } }
        for (tb in db.allTables()) {          // a role is taken out of the policies that name it; a policy left with no role is dropped
            for (p in tb.policies.toList()) if (p.roles.any { it in roles }) {
                val before = p.roles; p.roles = p.roles.filter { it !in roles }
                if (p.roles.isEmpty()) { tb.policies.remove(p); s.undo += { p.roles = before; tb.policies += p } } else s.undo += { p.roles = before }
            }
        }
        return Result.Command("DROP OWNED")
    }

    // ---- CREATE TABLE AS, materialized views ----------------------------------------------------------------------------------------------

    fun createTableAs(st: S.CreateTableAs): Result {
        val schema = s.createSchemaOf(st.name, st.persistence)
        val kind = if (st.materialized) "materialized view" else "table"
        val tag = if (st.materialized) "CREATE MATERIALIZED VIEW" else "SELECT"
        if (db.table(schema, st.name.name) != null || db.view(schema, st.name.name) != null || db.sequence(schema, st.name.name) != null) {
            if (st.ifNotExists) return Result.Command(if (st.materialized) tag else "CREATE TABLE AS")
            throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${st.name.name}\" already exists")
        }
        val deps = LinkedHashSet<Relation>()
        val bindings = LinkedHashMap<Pair<String?, String>, Relation>()
        s.queries.dependencies = deps; s.queries.bindingRecorder = bindings
        val plan = try { s.queries.planSelect(st.query, Analyzer(s.session), null) } finally { s.queries.dependencies = null; s.queries.bindingRecorder = null }
        if (st.columnNames.size > plan.columns.size) throw PgException(SqlState.SYNTAX_ERROR, "too many column names were specified")
        val cols = plan.columns.mapIndexed { i, ci -> Column(st.columnNames.getOrNull(i) ?: ci.name, if (ci.type === UnknownType) Text else ci.type, false, null) }
        cols.groupBy { it.name }.filter { it.value.size > 1 }.keys.firstOrNull()?.let { throw PgException(SqlState.DUPLICATE_COLUMN, "column \"$it\" specified more than once") }
        val table = Table(schema, st.name.name, cols, ArrayList())
        table.unlogged = st.persistence == 'u'
        if (isTempSchema(schema)) table.onCommit = st.onCommit ?: "PRESERVE"
        if (st.materialized) { table.matviewQuery = st.query; table.matviewDeps = deps; table.matviewBindings = bindings; table.populated = st.withData }
        table.createdBy = s.topXid
        db.addTable(table); s.undo += { db.dropTable(table) }
        if (table.onCommit == "DELETE" || table.onCommit == "DROP") s.registerOnCommit(table)
        var n = 0
        if (st.withData) n = fill(table, plan)
        return Result.Command("SELECT $n")
    }

    private fun fill(t: Table, plan: Queries.QueryPlan): Int {
        val ctx = EvalContext(emptyArray(), s)
        val rows = plan.run(ctx, s.snapshot())
        for (r in rows) s.dml.insertRow(t, Array(t.columns.size) { i -> r[i]?.let { v -> BCast.convert(v, plan.columns[i].type.let { if (it === UnknownType) Text else it }, t.columns[i].type, true, s.session) } }, ctx, emptyList())
        return rows.size
    }

    fun refreshMatView(st: S.RefreshMatView): Result {
        val t = s.tableOf(st.name)
        val q = t.matviewQuery ?: throw PgException("42809", "\"${t.name}\" is not a materialized view")
        if (st.concurrently) {
            if (!t.populated) throw PgException("55000", "CONCURRENTLY cannot be used when the materialized view is not populated")
            if (t.constraints.none { it.where == null && it.keyExprs == null })
                throw PgException("55000", "cannot refresh materialized view \"${t.schema}.${t.name}\" concurrently").also { it.hint = "Create a unique index with no WHERE clause on one or more columns of the materialized view." }
        }
        val snap = s.snapshot()
        for (v in t.data.scan().filter { it.visibleTo(snap) }) s.dml.claim(t, v) { true }
        val wasPopulated = t.populated
        if (st.withData) {
            val deps = LinkedHashSet<Relation>()
            s.queries.dependencies = deps
            val plan = try { s.queries.planBound(q, t.matviewBindings, Analyzer(s.session), t.matviewColumnAliases) } finally { s.queries.dependencies = null }
            fill(t, plan); t.populated = true; t.matviewDeps = deps
        } else t.populated = false
        s.undo += { t.populated = wasPopulated }
        return Result.Command("REFRESH MATERIALIZED VIEW")
    }

    fun dropMatView(st: S.DropView): Result {
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val t = db.table(schema, n.name)
            if (t == null || t.matviewQuery == null) {
                if (t != null) throw PgException("42809", "\"${n.name}\" is not a materialized view").also { it.hint = "Use DROP TABLE to remove a table." }
                if (db.view(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a materialized view").also { it.hint = "Use DROP VIEW to remove a view." }
                if (st.ifExists) continue
                throw PgException(SqlState.UNDEFINED_TABLE, "materialized view \"${n.name}\" does not exist")
            }
            val readers = db.viewsReading(t)
            if (readers.isNotEmpty() && !st.cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop materialized view ${n.name} because other objects depend on it").withDetail("view ${readers.first().name} depends on materialized view ${n.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for (v in readers) { db.dropView(v); s.undo += { db.addView(v) } }
            db.dropTable(t); s.undo += { db.addTable(t) }
        }
        return Result.Command("DROP MATERIALIZED VIEW")
    }
}
