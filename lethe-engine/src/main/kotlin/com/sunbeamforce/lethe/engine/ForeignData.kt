// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import com.sunbeamforce.lethe.sql.Statement as S
import java.util.concurrent.CopyOnWriteArrayList

/** A foreign-data wrapper. Lethe has no handler function, so no wrapper can reach a remote table (plan M10 W10). */
internal class ForeignDataWrapper(
    var name: String,
    override var owner: String,
    var options: List<Pair<String, String>>,
) : AclHolder {
    override var acl: List<AclEntry>? = null
}

/** A foreign server: a named use of a wrapper, with options (host, port, ...). */
internal class ForeignServer(
    var name: String,
    val wrapper: ForeignDataWrapper,
    val type: String?,
    var version: String?,
    var options: List<Pair<String, String>>,
    override var owner: String,
) : AclHolder {
    override var acl: List<AclEntry>? = null
}

/** What a role uses to reach a server; [user] is the empty string for PUBLIC. */
internal class UserMapping(val server: ForeignServer, val user: String, var options: List<Pair<String, String>>)

/** The foreign-data objects of a database, in creation order. */
internal class ForeignDataStore {
    private val wrappers = CopyOnWriteArrayList<ForeignDataWrapper>()
    private val servers = CopyOnWriteArrayList<ForeignServer>()
    private val mappings = CopyOnWriteArrayList<UserMapping>()

    fun wrappers(): List<ForeignDataWrapper> = wrappers.toList()
    fun servers(): List<ForeignServer> = servers.toList()
    fun mappings(): List<UserMapping> = mappings.toList()

    fun wrapper(name: String) = wrappers.firstOrNull { it.name == name }
    fun server(name: String) = servers.firstOrNull { it.name == name }
    fun mapping(server: ForeignServer, user: String) = mappings.firstOrNull { it.server === server && it.user == user }

    fun add(wrapper: ForeignDataWrapper) { wrappers += wrapper }
    fun add(server: ForeignServer) { servers += server }
    fun add(mapping: UserMapping) { mappings += mapping }
    fun remove(wrapper: ForeignDataWrapper) { wrappers -= wrapper }
    fun remove(server: ForeignServer) { servers -= server }
    fun remove(mapping: UserMapping) { mappings -= mapping }
}

/**
 * The statements about foreign-data wrappers, servers and user mappings (plan M10 W10). They are catalog objects only:
 * Lethe reaches no remote server, so a wrapper never has a handler and a foreign table cannot be read.
 */
internal class ForeignData(private val s: EngineSession) {
    private val db get() = s.db
    private val store get() = db.foreign

    // ---- options ------------------------------------------------------------------------------------------------------

    /** The option list after [changes]: ADD, SET and DROP in order (a CREATE or an entry without action only adds). */
    fun applyOptions(
        current: List<Pair<String, String>>,
        changes: List<S.ForeignOption>,
    ): List<Pair<String, String>> {
        val options = current.toMutableList()
        for (change in changes) {
            val at = options.indexOfFirst { it.first == change.name }
            when (change.action) {
                null, "ADD" -> {
                    if (at >= 0) throw PgException("42710", "option \"${change.name}\" provided more than once")
                    options += change.name to change.value.orEmpty()
                }
                "SET" -> {
                    if (at < 0) throw notFound(change.name)
                    options[at] = change.name to change.value.orEmpty()
                }
                else -> {
                    if (at < 0) throw notFound(change.name)
                    options.removeAt(at)
                }
            }
        }
        return options
    }

    private fun notFound(option: String) = PgException(SqlState.UNDEFINED_OBJECT, "option \"$option\" not found")

    // ---- lookups and permissions -----------------------------------------------------------------------------------

    private fun wrapperNamed(name: String) = store.wrapper(name)
        ?: throw PgException(SqlState.UNDEFINED_OBJECT, "foreign-data wrapper \"$name\" does not exist")

    private fun serverNamed(name: String) = store.server(name)
        ?: throw PgException(SqlState.UNDEFINED_OBJECT, "server \"$name\" does not exist")

    private fun requireSuperuser(action: String, name: String, article: String) {
        if (db.isSuper(s.currentUserName())) return
        throw PgException("42501", "permission denied to $action foreign-data wrapper \"$name\"")
            .also { it.hint = "Must be superuser to $action $article foreign-data wrapper." }
    }

    /** USAGE on a wrapper or server: its owner, a member of the owner, or a role the access list names. */
    private fun requireUsage(holder: AclHolder, kind: Char, noun: String, name: String) {
        if (!s.enforce.active()) return
        val role = s.enforce.role()
        val owner = holder.owner.ifEmpty { "postgres" }
        if (!s.grants.holds(role, kind, owner, holder.acl, 'U')) s.enforce.denied(noun, name)
    }

    /** The role a user mapping is for: its name, or the empty string for PUBLIC. */
    private fun mappedRole(user: String): String {
        val role = when (user) {
            "public" -> return ""
            "\$current_user" -> s.currentUserName()
            "\$session_user" -> s.userName
            else -> user
        }
        val known = role == s.userName || role == "postgres" || db.roles.contains(role)
        if (!known) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$role\" does not exist")
        return role
    }

    private fun notice(message: String, detail: String? = null) {
        s.notices += PgNotice("NOTICE", "00000", message, detail)
    }

    // ---- wrappers -------------------------------------------------------------------------------------------------------

    /** HANDLER and VALIDATOR name functions that must exist; none can, since no function can return `fdw_handler`. */
    private fun requireNoFunction(function: S.FdwFunction, label: String) {
        val name = function.name ?: return
        val exists = db.functionsNamed(name.schema ?: "public", name.name).isNotEmpty()
        if (!exists) throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${name.name}() does not exist")
        throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "foreign-data wrapper ${label}s are not supported")
    }

    fun createWrapper(st: S.CreateForeignDataWrapper): Result {
        requireSuperuser("create", st.name, "a")
        if (store.wrapper(st.name) != null) {
            throw PgException("42710", "foreign-data wrapper \"${st.name}\" already exists")
        }
        requireNoFunction(st.handler, "handler")
        requireNoFunction(st.validator, "validator")
        val wrapper = ForeignDataWrapper(st.name, s.currentUserName(), applyOptions(emptyList(), st.options))
        store.add(wrapper)
        db.oidOf(wrapper)
        s.undo += { store.remove(wrapper) }
        return Result.Command("CREATE FOREIGN DATA WRAPPER")
    }

    fun alterWrapper(st: S.AlterForeignDataWrapper): Result {
        val wrapper = wrapperNamed(st.name)
        requireSuperuser("alter", st.name, "a")
        requireNoFunction(st.handler, "handler")
        requireNoFunction(st.validator, "validator")
        val before = wrapper.options
        wrapper.options = applyOptions(before, st.options)
        s.undo += { wrapper.options = before }
        return Result.Command("ALTER FOREIGN DATA WRAPPER")
    }

    // ---- servers --------------------------------------------------------------------------------------------------------

    fun createServer(st: S.CreateForeignServer): Result {
        if (store.server(st.name) != null) {
            if (st.ifNotExists) {
                notice("server \"${st.name}\" already exists, skipping")
                return Result.Command("CREATE SERVER")
            }
            throw PgException("42710", "server \"${st.name}\" already exists")
        }
        val wrapper = wrapperNamed(st.wrapper)
        requireUsage(wrapper, 'F', "foreign-data wrapper", wrapper.name)
        val server = ForeignServer(
            st.name, wrapper, st.type, st.version, applyOptions(emptyList(), st.options), s.currentUserName(),
        )
        store.add(server)
        db.oidOf(server)
        s.undo += { store.remove(server) }
        return Result.Command("CREATE SERVER")
    }

    fun alterServer(st: S.AlterForeignServer): Result {
        val server = serverNamed(st.name)
        s.enforce.requireOwner(server, "foreign server", server.name)
        val options = server.options
        val version = server.version
        server.options = applyOptions(options, st.options)
        if (st.versionGiven) server.version = st.version
        s.undo += {
            server.options = options
            server.version = version
        }
        return Result.Command("ALTER SERVER")
    }

    // ---- user mappings ----------------------------------------------------------------------------------------------

    private fun mappingLabel(mapping: UserMapping) =
        "user mapping for ${mapping.user.ifEmpty { "public" }} on server ${mapping.server.name}"

    /** A mapping for yourself needs USAGE on the server, a mapping for anyone else (or PUBLIC) its ownership. */
    private fun requireMappingRights(server: ForeignServer, role: String) {
        if (!s.enforce.active()) return
        if (role.isNotEmpty() && role == s.enforce.role()) {
            requireUsage(server, 'V', "foreign server", server.name)
        } else {
            s.enforce.requireOwner(server, "foreign server", server.name)
        }
    }

    fun createMapping(st: S.CreateUserMapping): Result {
        val role = mappedRole(st.user)
        val server = serverNamed(st.server)
        requireMappingRights(server, role)
        if (store.mapping(server, role) != null) {
            val label = "user mapping for \"${role.ifEmpty { "public" }}\" already exists for server \"${server.name}\""
            if (st.ifNotExists) {
                notice("$label, skipping")
                return Result.Command("CREATE USER MAPPING")
            }
            throw PgException("42710", label)
        }
        val mapping = UserMapping(server, role, applyOptions(emptyList(), st.options))
        store.add(mapping)
        db.oidOf(mapping)
        s.undo += { store.remove(mapping) }
        return Result.Command("CREATE USER MAPPING")
    }

    private fun mappingFor(user: String, serverName: String, missingOk: Boolean): UserMapping? {
        val role = mappedRole(user)
        val server = serverNamed(serverName)
        requireMappingRights(server, role)
        val mapping = store.mapping(server, role)
        if (mapping == null && !missingOk) {
            throw PgException(
                SqlState.UNDEFINED_OBJECT,
                "user mapping for \"${role.ifEmpty { "public" }}\" does not exist for server \"${server.name}\"",
            )
        }
        return mapping
    }

    fun alterMapping(st: S.AlterUserMapping): Result {
        val mapping = mappingFor(st.user, st.server, false) ?: return Result.Command("ALTER USER MAPPING")
        val before = mapping.options
        mapping.options = applyOptions(before, st.options)
        s.undo += { mapping.options = before }
        return Result.Command("ALTER USER MAPPING")
    }

    fun dropMapping(st: S.DropUserMapping): Result {
        val role = mappedRole(st.user)
        val server = store.server(st.server)
        if (server == null) {
            if (st.ifExists) {
                notice("server \"${st.server}\" does not exist, skipping")
                return Result.Command("DROP USER MAPPING")
            }
            throw PgException(SqlState.UNDEFINED_OBJECT, "server \"${st.server}\" does not exist")
        }
        requireMappingRights(server, role)
        val mapping = store.mapping(server, role)
        if (mapping == null) {
            val label = "user mapping for \"${role.ifEmpty { "public" }}\" does not exist for server \"${server.name}\""
            if (st.ifExists) {
                notice("$label, skipping")
                return Result.Command("DROP USER MAPPING")
            }
            throw PgException(SqlState.UNDEFINED_OBJECT, label)
        }
        store.remove(mapping)
        s.undo += { store.add(mapping) }
        return Result.Command("DROP USER MAPPING")
    }

    // ---- owner, name, comment ---------------------------------------------------------------------------------------------

    private fun requireRole(name: String) {
        val known = name == s.userName || name == "postgres" || db.roles.contains(name)
        if (!known) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$name\" does not exist")
    }

    private fun changeOwner(holder: AclHolder, owner: String) {
        val before = holder.owner
        val acl = holder.acl
        holder.owner = owner
        if (acl != null) holder.acl = Acls.newOwner(acl, before, owner)
        s.undo += {
            holder.owner = before
            holder.acl = acl
        }
    }

    /** `ALTER FOREIGN DATA WRAPPER|SERVER name OWNER TO role`. */
    fun setOwner(st: S.AlterOwner): Result {
        val owner = if (st.newOwner == "\$current_user") s.currentUserName() else st.newOwner
        requireRole(owner)
        if (st.kind == "WRAPPER") {
            val wrapper = wrapperNamed(st.name.name)
            s.enforce.requireOwner(wrapper, "foreign-data wrapper", wrapper.name)
            if (!db.isSuper(owner)) {
                throw PgException("42501", "permission denied to change owner of foreign-data wrapper \"${wrapper.name}\"")
                    .also { it.hint = "The owner of a foreign-data wrapper must be a superuser." }
            }
            changeOwner(wrapper, owner)
            return Result.Command("ALTER FOREIGN DATA WRAPPER")
        }
        val server = serverNamed(st.name.name)
        s.enforce.requireOwner(server, "foreign server", server.name)
        // the new owner needs USAGE on the wrapper, but a superuser may hand a server to any role
        val usable = db.isSuper(owner) || s.grants.holds(owner, 'F', server.wrapper.owner, server.wrapper.acl, 'U')
        if (s.enforce.active() && !usable) s.enforce.denied("foreign-data wrapper", server.wrapper.name)
        changeOwner(server, owner)
        return Result.Command("ALTER SERVER")
    }

    /** `ALTER FOREIGN DATA WRAPPER|SERVER name RENAME TO new`. */
    fun rename(st: S.RenameAny): Result {
        val isWrapper = st.kind == "FOREIGN DATA WRAPPER"
        val name = st.name.name
        val tag = if (isWrapper) "ALTER FOREIGN DATA WRAPPER" else "ALTER SERVER"
        val holder: AclHolder = (if (isWrapper) store.wrapper(name) else store.server(name)) ?: run {
            if (st.ifExists) return Result.Command(tag)
            if (isWrapper) wrapperNamed(name) else serverNamed(name)
            return Result.Command(tag)
        }
        s.enforce.requireOwner(holder, if (isWrapper) "foreign-data wrapper" else "foreign server", name)
        val taken = if (isWrapper) store.wrapper(st.to) != null else store.server(st.to) != null
        if (taken) {
            throw PgException("42710", "${if (isWrapper) "foreign-data wrapper" else "server"} \"${st.to}\" already exists")
        }
        if (holder is ForeignDataWrapper) holder.name = st.to else if (holder is ForeignServer) holder.name = st.to
        s.undo += { if (holder is ForeignDataWrapper) holder.name = name else if (holder is ForeignServer) holder.name = name }
        return Result.Command(tag)
    }

    /** The owner check COMMENT ON FOREIGN DATA WRAPPER|SERVER makes; the object must exist. */
    fun requireForComment(objectType: String, name: String) {
        if (objectType == "OBJECT_FDW") {
            val wrapper = wrapperNamed(name)
            s.enforce.requireOwner(wrapper, "foreign-data wrapper", name)
        } else {
            val server = serverNamed(name)
            s.enforce.requireOwner(server, "foreign server", name)
        }
    }

    // ---- DROP ---------------------------------------------------------------------------------------------------------

    /** What depends on a server, in the order the server reports it: its user mappings. */
    private fun dependentsOf(server: ForeignServer): List<Pair<String, Any>> {
        val mappings = store.mappings().filter { it.server === server }
            .map { "${mappingLabel(it)} depends on server ${server.name}" to it as Any }
        val tables = db.allTables().filter { it.foreignServer === server }
            .map { "foreign table ${it.name} depends on server ${server.name}" to it as Any }
        return mappings + tables
    }

    fun drop(st: S.DropForeign): Result {
        val tag = if (st.kind == "WRAPPER") "DROP FOREIGN DATA WRAPPER" else "DROP SERVER"
        for (name in st.names) {
            if (st.kind == "WRAPPER") dropWrapper(name, st) else dropServer(name, st)
        }
        return Result.Command(tag)
    }

    private fun dropWrapper(name: String, st: S.DropForeign) {
        val wrapper = store.wrapper(name)
        if (wrapper == null) {
            if (st.ifExists) return notice("foreign-data wrapper \"$name\" does not exist, skipping")
            throw PgException(SqlState.UNDEFINED_OBJECT, "foreign-data wrapper \"$name\" does not exist")
        }
        s.enforce.requireOwner(wrapper, "foreign-data wrapper", name)
        val servers = store.servers().filter { it.wrapper === wrapper }
        val lines = servers.flatMap { server ->
            listOf("server ${server.name} depends on foreign-data wrapper $name" to server) + dependentsOf(server)
        }
        removeDependents(lines, "foreign-data wrapper", name, st.cascade)
        store.remove(wrapper)
        s.undo += { store.add(wrapper) }
    }

    private fun dropServer(name: String, st: S.DropForeign) {
        val server = store.server(name)
        if (server == null) {
            if (st.ifExists) return notice("server \"$name\" does not exist, skipping")
            throw PgException(SqlState.UNDEFINED_OBJECT, "server \"$name\" does not exist")
        }
        s.enforce.requireOwner(server, "foreign server", name)
        removeDependents(dependentsOf(server), "server", name, st.cascade)
        store.remove(server)
        s.undo += { store.add(server) }
    }

    /** `DROP OWNED BY roles`: the wrappers and servers the roles own and the user mappings made for them. */
    fun dropOwnedBy(roles: List<String>, cascade: Boolean) {
        val wrappers = store.wrappers().filter { it.owner.ifEmpty { "postgres" } in roles }
        val servers = store.servers().filter { it.owner.ifEmpty { "postgres" } in roles || it.wrapper in wrappers }
        val ownMappings = store.mappings().filter { it.user in roles || it.server in servers }
        val strangers = servers.flatMap { server ->
            val wrapperLine = if (server.owner.ifEmpty { "postgres" } in roles) emptyList() else
                listOf("server ${server.name} depends on foreign-data wrapper ${server.wrapper.name}" to server)
            wrapperLine + dependentsOf(server).filter { (it.second as UserMapping).user !in roles }
        }
        if (strangers.isNotEmpty() && !cascade) {
            throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop desired object(s) because other objects depend on them")
                .withDetail(strangers.joinToString("\n") { it.first })
                .also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
        }
        for (mapping in ownMappings) { store.remove(mapping); s.undo += { store.add(mapping) } }
        for (server in servers) { store.remove(server); s.undo += { store.add(server) } }
        for (wrapper in wrappers) { store.remove(wrapper); s.undo += { store.add(wrapper) } }
    }

    /**
     * Without CASCADE the dependents are an error, listed one to a line; with it they are dropped and reported in the
     * NOTICE the server writes ("drop cascades to 3 other objects").
     */
    private fun removeDependents(lines: List<Pair<String, Any>>, noun: String, name: String, cascade: Boolean) {
        if (lines.isEmpty()) return
        if (!cascade) {
            throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop $noun $name because other objects depend on it")
                .withDetail(lines.joinToString("\n") { it.first })
                .also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
        }
        val cascades = lines.map { it.first.substringBefore(" depends on ") }
        if (cascades.size == 1) {
            notice("drop cascades to ${cascades[0]}")
        } else {
            notice("drop cascades to ${cascades.size} other objects", cascades.joinToString("\n") { "drop cascades to $it" })
        }
        for ((_, dependent) in lines) {
            when (dependent) {
                is ForeignServer -> { store.remove(dependent); s.undo += { store.add(dependent) } }
                is UserMapping -> { store.remove(dependent); s.undo += { store.add(dependent) } }
                is Table -> { db.dropTable(dependent); s.undo += { db.addTable(dependent) } }
            }
        }
    }
}
