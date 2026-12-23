// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/** GRANT, REVOKE, role memberships and default privileges: the access lists are kept and answered (`has_*_privilege`, catalogs); enforcing them comes later. */
internal class Grants(private val s: EngineSession, private val extras: Extras) {
    private val db get() = s.db

    /** What a GRANT or REVOKE acts on: its kind letter (see [Acls]), how the server names it in messages, its owner and where its access list lives. */
    private class Target(val kind: Char, val noun: String, val name: String, val owner: String, val get: () -> List<AclEntry>?, val set: (List<AclEntry>?) -> Unit, val table: AclHolder? = null)

    private fun roleName(n: String): String = when (n) {
        "public" -> ""
        "\$current_user" -> s.currentUserName(); "\$session_user" -> s.sessionUserName()
        else -> { if (!extras.isRole(n)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$n\" does not exist"); n }
    }

    private fun foreignWrapper(name: String) = db.foreign.wrapper(name)
        ?: throw PgException(SqlState.UNDEFINED_OBJECT, "foreign-data wrapper \"$name\" does not exist")

    private fun foreignServer(name: String) = db.foreign.server(name)
        ?: throw PgException(SqlState.UNDEFINED_OBJECT, "server \"$name\" does not exist")

    private fun holder(h: AclHolder, kind: Char, noun: String, name: String) =
        Target(kind, noun, name, h.owner, { h.acl }, { a -> val old = h.acl; h.acl = a; s.undo += { h.acl = old } }, h)

    private fun relationTarget(n: QName): Target {
        val schema = s.schemaOf(n)
        db.table(schema, n.name)?.let { return holder(it, 'r', if (it.matviewQuery != null) "table" else "table", n.name) }
        db.view(schema, n.name)?.let { return holder(it, 'r', "view", n.name) }
        db.sequence(schema, n.name)?.let { return holder(it, 'S', "sequence", n.name) }
        throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${n.name}\" does not exist")
    }

    private fun targets(st: S.Grant): List<Target> = when {
        st.allInSchema -> st.objects.flatMap { o ->
            val schema = o.name.name
            if (!db.hasSchema(schema)) throw PgException("3F000", "schema \"$schema\" does not exist")
            when (st.kind) {
                "TABLE" -> (db.allTables().filter { it.schema == schema }.map { holder(it, 'r', "table", it.name) } + db.allViews().filter { it.schema == schema }.map { holder(it, 'r', "view", it.name) })
                "SEQUENCE" -> db.allSequences().filter { it.first == schema }.map { holder(it.second, 'S', "sequence", it.second.name) }
                "FUNCTION", "PROCEDURE", "ROUTINE" -> db.allFunctions().filter { it.schema == schema && (st.kind == "ROUTINE" || it.procedure == (st.kind == "PROCEDURE")) }.map { holder(it, 'f', "function", it.name) }
                else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "GRANT ... ON ALL ${st.kind}S IN SCHEMA is not supported")
            }
        }
        else -> st.objects.map { o ->
            when (st.kind) {
                "TABLE", "SEQUENCE" -> relationTarget(o.name).also { t -> if (st.kind == "SEQUENCE" && t.kind != 'S') throw PgException("42809", "\"${o.name.name}\" is not a sequence") }
                "SCHEMA" -> {
                    val n = o.name.name
                    if (!db.hasSchema(n)) throw PgException("3F000", "schema \"$n\" does not exist")
                    Target('n', "schema", n, db.schemaOwner(n), { db.schemaAcls[n] }, { a -> val old = db.schemaAcls[n]; if (a == null) db.schemaAcls.remove(n) else db.schemaAcls[n] = a; s.undo += { if (old == null) db.schemaAcls.remove(n) else db.schemaAcls[n] = old } })
                }
                "DATABASE" -> {
                    val n = o.name.name
                    if (n != s.databaseName && n !in setOf("postgres", "template0", "template1")) throw PgException(SqlState.UNDEFINED_OBJECT, "database \"$n\" does not exist")
                    Target('d', "database", n, "postgres", { db.databaseAcls[n] }, { a -> val old = db.databaseAcls[n]; if (a == null) db.databaseAcls.remove(n) else db.databaseAcls[n] = a; s.undo += { if (old == null) db.databaseAcls.remove(n) else db.databaseAcls[n] = old } })
                }
                "FUNCTION", "PROCEDURE", "ROUTINE" -> {
                    val schema = s.schemaOf(o.name)
                    val cands = db.functionsNamed(schema, o.name.name)
                    val resolved = o.args?.map { TypeSupport.unwrap(TypeSupport.resolve(it)) }
                    val matches = if (resolved == null) cands else cands.filter { fn -> fn.inputParams.map { it.type.oid } == resolved.map { it.oid } }
                    if (matches.isEmpty()) throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${o.name.name}(${resolved?.joinToString(",") { TypeSupport.display(it) } ?: ""}) does not exist")
                    if (matches.size > 1) throw PgException("42725", "function name \"${o.name.name}\" is not unique").also { it.hint = "Specify the argument list to select the function unambiguously." }
                    val fnTarget = matches[0]
                    val sig = "${o.name.name}(${fnTarget.inputParams.joinToString(",") { TypeSupport.display(it.type) }})"
                    if (st.kind == "FUNCTION" && fnTarget.procedure) throw PgException("42809", "$sig is not a function")
                    if (st.kind == "PROCEDURE" && !fnTarget.procedure) throw PgException("42809", "$sig is not a procedure")
                    holder(fnTarget, 'f', if (fnTarget.procedure) "procedure" else "function", o.name.name)
                }
                "TYPE", "DOMAIN" -> {
                    val schema = o.name.schema ?: s.searchPath().firstOrNull { p -> db.enumTypeIn(p, o.name.name) != null || db.domainIn(p, o.name.name) != null } ?: "public"
                    val e = db.enumTypeIn(schema, o.name.name); val d = db.domainIn(schema, o.name.name)
                    if (e == null && d == null) throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${o.name.name}\" does not exist")
                    holder((e ?: d) as AclHolder, 'T', if (st.kind == "DOMAIN") "type" else "type", o.name.name)
                }
                "PARAMETER" -> {
                    val n = o.name.name.lowercase()
                    Target('p', "parameter", n, "postgres", { db.parameterAcls[n] }, { a -> val old = db.parameterAcls[n]; if (a == null || a.isEmpty() || a.toSet() == Acls.default('p', "postgres").toSet()) db.parameterAcls.remove(n) else db.parameterAcls[n] = a; s.undo += { if (old == null) db.parameterAcls.remove(n) else db.parameterAcls[n] = old } })
                }
                "LANGUAGE" -> Target('l', "language", o.name.name, "postgres", { null }, { })
                "FDW" -> holder(foreignWrapper(o.name.name), 'F', "foreign-data wrapper", o.name.name)
                "FOREIGN_SERVER" -> holder(foreignServer(o.name.name), 'V', "foreign server", o.name.name)
                else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "GRANT on ${st.kind} is not supported")
            }
        }
    }

    private val knownPrivileges: Set<String> get() = setOf("select", "insert", "update", "delete", "truncate", "references", "trigger", "usage", "create", "connect", "temporary", "temp", "execute", "set", "alter system") + (if (PostgresVersion.default.isAtLeast17) setOf("maintain") else emptySet())
    private fun letters(kind: Char, noun: String, specs: List<S.PrivSpec>?): String {
        if (specs == null) return Acls.allPrivileges(kind)
        val out = StringBuilder()
        for (p in specs) {
            if (p.name.equals("all", true) || p.name.equals("all privileges", true)) { out.append(Acls.allPrivileges(kind)); continue }
            if (p.name.lowercase() !in knownPrivileges) throw PgException(SqlState.SYNTAX_ERROR, "unrecognized privilege type \"${p.name}\"")
            out.append(Acls.letterOf(kind, p.name) ?: throw PgException("0LP01", "invalid privilege type ${p.name.uppercase()} for $noun"))
        }
        return Acls.sorted(out.toList())
    }

    /** The role the server records as the one granting: the owner when the current role is the owner, a member of it or a superuser; otherwise the current role. */
    private fun grantorFor(owner: String, requested: String?): String {
        requested?.let {
            val r = roleName(it)
            if (r != s.currentUserName() && !(s.engine.version.major >= 19 && db.isSuper(s.currentUserName()))) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "grantor must be current user")          // 19 lets a superuser name the grantor
            return r }
        val cur = s.currentUserName()
        return if (db.isSuper(cur) || cur == owner || owner in db.inheritedRoles(cur)) owner else cur
    }

    private fun apply(acl0: List<AclEntry>, st: S.Grant, grantees: List<String>, grantor: String, privs: String, owner: String): List<AclEntry> {
        var acl = acl0
        // 19 lets a superuser name any grantor, but the grantor can only pass on what it holds with the grant option: the rest is left out (a warning in the server)
        var wanted = privs
        if (st.isGrant && st.grantedBy != null && s.engine.version.major >= 19 && grantor != owner) {
            wanted = wanted.filter { p -> acl0.any { it.grantee == grantor && p in it.grantable } }
            if (wanted.isEmpty()) return acl0
        }
        for (g in grantees) acl = if (st.isGrant) Acls.grant(acl, g, grantor, wanted, st.grantOption) else Acls.revoke(acl, g, grantor, wanted, st.grantOption, st.cascade, owner)
        return acl
    }

    private fun columnMap(h: AclHolder?): java.util.concurrent.ConcurrentHashMap<String, List<AclEntry>>? = (h as? Table)?.columnAcls ?: (h as? View)?.columnAcls

    fun grant(st: S.Grant): Result {
        val tag = if (st.isGrant) "GRANT" else "REVOKE"
        val grantees = st.grantees.map(::roleName)
        for (t in targets(st)) {
            val cur = s.currentUserName()
            val who = db.inheritedRoles(cur)
            val grantor = grantorFor(t.owner, st.grantedBy)
            if (!db.isSuper(cur) && grantor != t.owner && st.grantedBy == null) {          // a role that holds nothing on the object cannot grant on it
                val have = t.get() ?: Acls.default(t.kind, t.owner)
                if (have.none { it.grantee in who || it.grantee == "" }) throw PgException("42501", "permission denied for ${t.noun} ${t.name}")
            }
            val tableSpecs = st.privileges?.filter { it.columns == null }
            val limit: String? = if (!st.isGrant || db.isSuper(cur) || grantor == t.owner) null else {          // a role that is not the owner passes on only the privileges it holds with the grant option
                val have = t.get() ?: Acls.default(t.kind, t.owner)
                Acls.ORDER.filter { l -> Acls.allows(have, who + cur, l, true) }
            }
            val colSpecs = st.privileges?.filter { it.columns != null } ?: emptyList()
            if (st.privileges == null || tableSpecs!!.isNotEmpty()) {
                val privs = letters(t.kind, t.noun, tableSpecs).let { p -> if (limit == null) p else p.filter { it in limit } }
                if (privs.isNotEmpty()) t.set(apply(t.get() ?: Acls.default(t.kind, t.owner), st, grantees, grantor, privs, t.owner))
                val map = columnMap(t.table)
                if (!st.isGrant && map != null) for ((col, before) in map.entries.map { it.key to it.value }) {          // revoking on the whole relation takes the column privileges away too
                    val after = apply(before, st, grantees, grantor, privs.filter { it in "arwx" }, t.owner)
                    if (after.isEmpty()) map.remove(col) else map[col] = after
                    s.undo += { map[col] = before }
                }
            }
            val map = columnMap(t.table)
            if (colSpecs.isNotEmpty() && map != null) for (spec in colSpecs) {
                val privs = letters('c', "column", listOf(spec))
                for (cn in spec.columns!!) {
                    val exists = (t.table as? Table)?.columns?.any { it.name == cn } ?: (t.table as? View)?.columns?.any { it.name == cn } ?: false
                    if (!exists) throw PgException("42703", "column \"$cn\" of relation \"${t.name}\" does not exist")
                    val before = map[cn]
                    val after = apply(before ?: emptyList(), st, grantees, grantor, privs, t.owner)
                    if (after.isEmpty()) map.remove(cn) else map[cn] = after
                    s.undo += { if (before == null) map.remove(cn) else map[cn] = before }
                }
            }
        }
        return Result.Command(tag)
    }

    // ---- role memberships ---------------------------------------------------------------------------------------------------------------

    fun grantRole(st: S.GrantRole): Result {
        val roles = st.roles.map { r -> if (!extras.isRole(r) || r.equals("public", true)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$r\" does not exist") else r }
        val members = st.members.map { m -> val n = roleName(m); if (n.isEmpty()) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"public\" does not exist") else n }
        val cur = s.currentUserName()
        val grantor = st.grantedBy?.let(::roleName) ?: if (db.isSuper(cur)) "postgres" else cur
        for (r in roles) for (m in members) {
            if (st.isGrant) {
                if (r == m) throw PgException("0LP01", "role \"$m\" is a member of role \"$r\"")
                if (r in db.memberOf(m).minus(m) == false && m in db.memberOf(r)) throw PgException("0LP01", "role \"$r\" is a member of role \"$m\"")
                val existing = db.memberships.firstOrNull { it.role == r && it.member == m && it.grantor == grantor }
                val inheritDefault = db.roleAttrs[m]?.inherit ?: true
                val next = Membership(r, m, grantor, st.admin ?: existing?.admin ?: false, st.inherit ?: existing?.inherit ?: inheritDefault, st.set ?: existing?.set ?: true)
                if (existing != null) { db.memberships.remove(existing); s.undo += { db.memberships.add(existing) } }
                db.memberships.add(next); s.undo += { db.memberships.remove(next) }
            } else {
                val rows = db.memberships.filter { it.role == r && it.member == m && (it.grantor == grantor || db.isSuper(cur)) }
                for (row in rows) {
                    db.memberships.remove(row); s.undo += { db.memberships.add(row) }
                    val optionOnly = st.admin == false || st.inherit == false || st.set == false
                    if (optionOnly) {
                        val kept = row.copy(admin = if (st.admin == false) false else row.admin, inherit = if (st.inherit == false) false else row.inherit, set = if (st.set == false) false else row.set)
                        db.memberships.add(kept); s.undo += { db.memberships.remove(kept) }
                    }
                }
            }
        }
        return Result.Command(if (st.isGrant) "GRANT ROLE" else "REVOKE ROLE")
    }

    // ---- default privileges -------------------------------------------------------------------------------------------------------------

    fun alterDefaultPrivileges(st: S.AlterDefaultPrivileges): Result {
        val a = st.action
        val kind = when (a.kind) { "TABLE" -> 'r'; "SEQUENCE" -> 'S'; "FUNCTION", "ROUTINE", "PROCEDURE" -> 'f'; "TYPE", "DOMAIN" -> 'T'; "SCHEMA" -> 'n'; else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "ALTER DEFAULT PRIVILEGES on ${a.kind} is not supported") }
        val noun = when (kind) { 'r' -> "table"; 'S' -> "sequence"; 'f' -> "function"; 'T' -> "type"; else -> "schema" }
        val roles = if (st.forRoles.isEmpty()) listOf(s.currentUserName()) else st.forRoles.map { r -> if (!extras.isRole(r)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$r\" does not exist") else r }
        for (sc in st.schemas) if (!db.hasSchema(sc)) throw PgException("3F000", "schema \"$sc\" does not exist")
        val grantees = a.grantees.map(::roleName)
        val privs = letters(kind, noun, a.privileges)
        for (role in roles) for (schema in (st.schemas.ifEmpty { listOf<String?>(null) })) {
            val existing = db.defaultAcls.firstOrNull { it.role == role && it.schema == schema && it.kind == kind }
            val start = existing?.acl ?: if (schema == null) Acls.default(kind, role) else emptyList()
            var acl = start
            for (g in grantees) acl = if (a.isGrant) Acls.grant(acl, g, role, privs, a.grantOption) else Acls.revoke(acl, g, role, privs, a.grantOption, a.cascade, role)
            if (existing != null) { db.defaultAcls.remove(existing); s.undo += { db.defaultAcls.add(existing) } }
            val drop = if (schema == null) acl.toSet() == Acls.default(kind, role).toSet() else acl.isEmpty()
            if (!drop) { val row = DefaultAcl(role, schema, kind, acl); db.defaultAcls.add(row); s.undo += { db.defaultAcls.remove(row) } }
        }
        return Result.Command("ALTER DEFAULT PRIVILEGES")
    }

    // ---- questions ------------------------------------------------------------------------------------------------------------------------

    /** Does [role] hold [letter] on an object of [kind] (with [option]: the right to pass it on)? Superusers and owners hold everything. */
    fun holds(role: String, kind: Char, owner: String, acl: List<AclEntry>?, letter: Char, option: Boolean = false): Boolean {
        if (db.isSuper(role)) return true
        val who = db.inheritedRoles(role)
        if (owner in who) return true
        if (!option) {          // the predefined roles that stand for rights on everything
            if ("pg_read_all_data" in who && ((kind == 'r' || kind == 'S') && letter == 'r' || kind == 'n' && letter == 'U')) return true
            if ("pg_maintain" in who && kind == 'r' && letter == 'm') return true
            if ("pg_write_all_data" in who && ((kind == 'r' && letter in "awd") || (kind == 'S' && letter == 'w') || kind == 'n' && letter == 'U')) return true
        }
        return Acls.allows(acl ?: Acls.default(kind, owner), who, letter, option)
    }

    /** Parses a privilege list (`SELECT, INSERT WITH GRANT OPTION`) into (letter, option) pairs. */
    fun parseList(kind: Char, text: String): List<Pair<Char, Boolean>> = text.split(',').map { part ->
        val t = part.trim().lowercase()
        val withOption = t.endsWith(" with grant option")
        val name = t.removeSuffix(" with grant option").trim()
        (Acls.letterOf(kind, name) ?: throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized privilege type: \"${part.trim()}\"")) to withOption
    }

    // ---- has_*_privilege and pg_has_role --------------------------------------------------------------------------------------------------

    private fun userOf(v: Any?): String = when (v) {
        is Long -> if (v == 10L) "postgres" else db.roles.firstOrNull { db.roleOid(it) == v } ?: throw PgException(SqlState.UNDEFINED_OBJECT, "role with OID $v does not exist")
        is Int -> userOf(v.toLong())
        is PgReg -> userOf(v.oid)
        else -> { val n = v as String; if (!extras.isRole(n) || n.equals("public", true)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$n\" does not exist"); n }
    }

    private fun relationOf(v: Any?): Relation? = when (v) {
        is String -> { val parts = QualifiedNames.parse(v); s.relationOf(QName(if (parts.size == 2) parts[0] else null, parts.last())) }
        else -> { val oid = (v as Number).toLong(); (db.allTables() + db.allViews()).firstOrNull { db.oidOf(it) == oid } }
    }

    private fun anyHeld(user: String, kind: Char, owner: String, acl: List<AclEntry>?, list: List<Pair<Char, Boolean>>) = list.any { (l, o) -> holds(user, kind, owner, acl, l, o) }

    /** The answer of `has_<kind>_privilege([user,] object, privilege)`; null for an object given by an oid that does not exist. */
    fun hasPrivilege(fn: String, v: List<Any?>): Boolean? {
        val noUser = if (fn == "has_column_privilege") v.size == 3 else v.size == 2
        if (v.any { it == null }) return null
        val user = if (noUser) s.currentUserName() else userOf(v[0])
        val a = if (noUser) v else v.drop(1)
        val priv = a.last() as String
        return when (fn) {
            "has_table_privilege" -> {
                val rel = relationOf(a[0]) ?: return null
                val h = rel as? AclHolder ?: return true
                anyHeld(user, 'r', h.owner, h.acl, parseList('r', priv))
            }
            "has_sequence_privilege" -> {
                val q = if (a[0] is String) { val parts = QualifiedNames.parse(a[0] as String); db.sequence(s.schemaOf(QName(if (parts.size == 2) parts[0] else null, parts.last())), parts.last()) ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"${parts.last()}\" does not exist") } else db.allSequences().firstOrNull { db.oidOf(it.second) == (a[0] as Number).toLong() }?.second ?: return null
                anyHeld(user, 'S', q.owner, q.acl, parseList('S', priv))
            }
            "has_column_privilege", "has_any_column_privilege" -> {
                val rel = relationOf(a[0]) ?: return null
                val h = rel as? AclHolder ?: return true
                val list = parseList('c', priv)
                val map = columnMap(h) ?: emptyMap()
                val who = db.inheritedRoles(user)
                val tableLevel = anyHeld(user, 'r', h.owner, h.acl, list)
                if (fn == "has_any_column_privilege") return tableLevel || map.values.any { acl -> list.any { (l, o) -> Acls.allows(acl, who, l, o) } }
                val cols = (rel as? Table)?.columns ?: (rel as View).columns
                val cn = if (a[1] is String) a[1] as String else cols.getOrNull((a[1] as Number).toInt() - 1)?.name ?: return null
                if (cols.none { it.name == cn }) throw PgException("42703", "column \"$cn\" of relation \"${rel.name}\" does not exist")
                tableLevel || list.any { (l, o) -> Acls.allows(map[cn] ?: emptyList(), who, l, o) }
            }
            "has_foreign_data_wrapper_privilege", "has_server_privilege" -> {
                val wrapperFn = fn == "has_foreign_data_wrapper_privilege"
                val target = a[0]
                val holder: AclHolder? = when {
                    target is String && wrapperFn -> db.foreign.wrapper(target)
                    target is String -> db.foreign.server(target)
                    wrapperFn -> db.foreign.wrappers().firstOrNull { db.oidOf(it) == (target as Number).toLong() }
                    else -> db.foreign.servers().firstOrNull { db.oidOf(it) == (target as Number).toLong() }
                }
                if (holder == null && target is Number) return null
                val kind = if (wrapperFn) 'F' else 'V'
                if (holder == null) {
                    val noun = if (wrapperFn) "foreign-data wrapper" else "server"
                    throw PgException(SqlState.UNDEFINED_OBJECT, "$noun \"$target\" does not exist")
                }
                anyHeld(user, kind, holder.owner, holder.acl, parseList(kind, priv))
            }
            "has_schema_privilege" -> {
                val n = if (a[0] is String) a[0] as String else (a[0] as Number).let { oid -> db.schemaNames().firstOrNull { namespaceOidOf(it) == oid.toLong() } ?: return null }
                if (!db.hasSchema(n)) throw PgException("3F000", "schema \"$n\" does not exist")
                anyHeld(user, 'n', db.schemaOwner(n), db.schemaAcls[n], parseList('n', priv))
            }
            "has_database_privilege" -> {
                val n = a[0]; if (n is String && n != s.databaseName && n != "postgres" && n != "template1" && n != "template0") throw PgException(SqlState.UNDEFINED_OBJECT, "database \"$n\" does not exist")
                anyHeld(user, 'd', "postgres", db.databaseAcls[n as? String ?: s.databaseName], parseList('d', priv))
            }
            "has_function_privilege" -> {
                val f = (if (a[0] is String) functionByText(a[0] as String) else (a[0] as Number).toLong().let { oid -> db.allFunctions().firstOrNull { db.oidOf(it) == oid } }) ?: return if (a[0] is String) true else null          // built-in functions: EXECUTE for everybody
                anyHeld(user, 'f', f.owner, f.acl, parseList('f', priv))
            }
            "has_type_privilege" -> {
                val oid = if (a[0] is String) s.regObject("regtype", a[0] as String).oid else (a[0] as Number).toLong()
                val h: AclHolder? = db.allEnums().firstOrNull { it.oid.toLong() == oid }?.let { it as AclHolder } ?: db.allDomains().firstOrNull { it.domainOid.toLong() == oid }
                if (h == null) { parseList('T', priv); return true }
                anyHeld(user, 'T', h.owner, h.acl, parseList('T', priv))
            }
            "has_language_privilege" -> {
                val n = a[0] as? String ?: return true
                if (n.lowercase() !in setOf("sql", "plpgsql", "c", "internal")) throw PgException(SqlState.UNDEFINED_OBJECT, "language \"$n\" does not exist")
                parseList('l', priv); true
            }
            else -> true
        }
    }
    /** A function written as `name(argument types)`, or null when no user function matches (a built-in one). */
    private fun functionByText(text: String): UserFunction? {
        val open = text.indexOf('('); val close = text.lastIndexOf(')')
        if (open < 0 || close < open) throw PgException("42601", "expected a left parenthesis")
        val parts = QualifiedNames.parse(text.substring(0, open).trim())
        val args = text.substring(open + 1, close).split(',').filter { it.isNotBlank() }.map { (s.resolveTypeName(it.trim()) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${it.trim()}\" does not exist")).oid }
        val schema = s.schemaOf(QName(if (parts.size == 2) parts[0] else null, parts.last()))
        return db.functionsNamed(schema, parts.last()).firstOrNull { f -> f.inputParams.map { it.type.oid } == args }
    }
    private fun namespaceOidOf(n: String): Long = Catalogs.namespaceOid(n)

    /** `pg_has_role([user,] role, 'MEMBER' | 'USAGE' | 'SET')`. */
    fun hasRole(v: List<Any?>): Boolean? {
        if (v.any { it == null }) return null
        val noUser = v.size == 2
        val user = if (noUser) s.currentUserName() else userOf(v[0])
        val role = userOf(v[v.size - 2]); val priv = (v.last() as String).trim().uppercase().removeSuffix(" WITH ADMIN OPTION")
        if (priv !in setOf("MEMBER", "USAGE", "SET")) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized privilege type: \"${v.last()}\"")
        if (db.isSuper(user) && priv != "MEMBER") return true
        if (user == role) return true
        return when (priv) { "MEMBER" -> role in db.memberOf(user) || db.isSuper(user); "USAGE" -> role in db.inheritedRoles(user); else -> role in db.settableRoles(user) }
    }

    /** `aclexplode(acl)`: one record (grantor, grantee, privilege_type, is_grantable) per privilege of each entry. */
    fun explode(acl: List<*>?): List<List<Any?>> {
        val names = mapOf('r' to "SELECT", 'a' to "INSERT", 'w' to "UPDATE", 'd' to "DELETE", 'D' to "TRUNCATE", 'x' to "REFERENCES", 't' to "TRIGGER", 'm' to "MAINTAIN", 'X' to "EXECUTE", 'U' to "USAGE", 'C' to "CREATE", 'T' to "TEMPORARY", 'c' to "CONNECT", 's' to "SET", 'A' to "ALTER SYSTEM")
        val out = ArrayList<List<Any?>>()
        for (x in acl ?: emptyList<Any?>()) { val e = Acls.parse(x as String); for (l in e.privs) out += listOf(db.roleOid(e.grantor), if (e.grantee.isEmpty()) 0L else db.roleOid(e.grantee), names[l], l in e.grantable) }
        return out
    }

    private fun roleOfOid(oid: Long): String = if (oid == 10L) "postgres" else db.roles.firstOrNull { db.roleOid(it) == oid } ?: throw PgException(SqlState.UNDEFINED_OBJECT, "role with OID $oid does not exist")

    /** `acldefault(type, owner)`: the list an object of that kind has before any GRANT. */
    fun aclDefault(type: String, ownerOid: Long): List<Any?> {
        val owner = roleOfOid(ownerOid)
        val acl = when (type) { "r" -> Acls.default('r', owner); "s" -> Acls.default('S', owner); "n" -> Acls.default('n', owner); "f" -> Acls.default('f', owner); "T" -> Acls.default('T', owner); "d" -> Acls.default('d', owner); "l" -> Acls.default('l', owner)
            "S", "F" -> listOf(AclEntry(owner, owner, "U", "")); "c" -> emptyList(); else -> throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized object type abbreviation: $type") }
        return acl.map { it.toString() }
    }

    /** `makeaclitem(grantee, grantor, privileges, grantable)`. */
    fun makeAclItem(grantee: Long, grantor: Long, privileges: String, grantable: Boolean): String {
        val names = mapOf("select" to 'r', "insert" to 'a', "update" to 'w', "delete" to 'd', "truncate" to 'D', "references" to 'x', "trigger" to 't', "execute" to 'X', "usage" to 'U', "create" to 'C', "connect" to 'c', "temporary" to 'T', "temp" to 'T')
        val letters = privileges.split(',').map { p -> names[p.trim().lowercase()] ?: throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized privilege type: \"${p.trim()}\"") }
        val g = if (grantee == 0L) "" else roleOfOid(grantee)
        val sorted = Acls.sorted(letters)
        return AclEntry(g, roleOfOid(grantor), sorted, if (grantable) sorted else "").toString()
    }
}
