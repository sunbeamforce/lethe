// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState

/** Anything that has an owner and an access control list (null: the default one, as the server shows it). */
internal interface AclHolder {
    var owner: String
    var acl: List<AclEntry>?
}

/** One entry of an access control list: [grantee]`=`[privs]`/`[grantor], with `*` after a privilege in [grantable]. An empty [grantee] is PUBLIC. Letters are kept in the server's order. */
internal data class AclEntry(val grantee: String, val grantor: String, val privs: String, val grantable: String) {
    override fun toString() = Acls.quote(grantee) + "=" + privs.map { if (it in grantable) "$it*" else "$it" }.joinToString("") + "/" + Acls.quote(grantor)
}

/** Privileges as the server models them: letters, default lists, GRANT and REVOKE on a list. */
internal object Acls {
    /** The order the server prints privilege letters in. */
    const val ORDER = "arwdDxtmXUCTcsA"

    fun sorted(letters: Iterable<Char>): String { val s = letters.toSet(); return ORDER.filter { it in s } }
    fun quote(name: String) = if (name.all { it.isLetterOrDigit() || it == '_' }) name else "\"" + name.replace("\"", "\"\"") + "\""

    /** Parses `grantee=privs/grantor` (the grantee may be empty, a letter may be followed by `*`). */
    fun parse(text: String, defaultGrantor: String? = null): AclEntry {
        val t = text.trim()
        val eq = t.indexOf('='); val slash = t.lastIndexOf('/')
        if (eq < 0) throw PgException("22P02", "invalid input syntax for type aclitem: \"$text\"").withDetail("Missing \"=\" sign.")
        if (slash < eq && defaultGrantor == null) throw PgException("22P02", "invalid input syntax for type aclitem: \"$text\"").withDetail("Missing \"/\" sign.")
        val end = if (slash < eq) t.length else slash
        fun name(s: String) = if (s.startsWith("\"") && s.endsWith("\"") && s.length >= 2) s.substring(1, s.length - 1).replace("\"\"", "\"") else s
        var privs = ""; var grant = ""
        for (c in t.substring(eq + 1, end)) {
            if (c == '*') { if (privs.isEmpty()) throw PgException("22P02", "invalid input syntax for type aclitem: \"$text\""); grant += privs.last(); continue }
            if (c !in ORDER) throw PgException("22P02", "invalid mode character: must be one of \"$ORDER\"")
            privs += c
        }
        return AclEntry(name(t.substring(0, eq)), if (slash < eq) defaultGrantor!! else name(t.substring(slash + 1)), sorted(privs.toList()), sorted(grant.toList()))
    }

    /** The access list an object has while it has none of its own. */
    fun default(kind: Char, owner: String): List<AclEntry> = when (kind) {
        'r' -> listOf(AclEntry(owner, owner, relationAll, ""))
        'S' -> listOf(AclEntry(owner, owner, "rwU", ""))
        'n' -> listOf(AclEntry(owner, owner, "UC", ""))
        'f' -> listOf(AclEntry("", owner, "X", ""), AclEntry(owner, owner, "X", ""))
        'T', 'l' -> listOf(AclEntry("", owner, "U", ""), AclEntry(owner, owner, "U", ""))
        'p' -> listOf(AclEntry(owner, owner, "sA", ""))
        'd' -> listOf(AclEntry("", owner, "Tc", ""), AclEntry(owner, owner, "CTc", ""))
        'F', 'V' -> listOf(AclEntry(owner, owner, "U", ""))          // a foreign-data wrapper and a foreign server: usage for the owner only
        else -> emptyList()
    }

    /** The privileges of a table: PostgreSQL 17 adds MAINTAIN (letter `m`). */
    val relationAll: String get() = if (PostgresVersion.default.isAtLeast17) "arwdDxtm" else "arwdDxt"

    fun allPrivileges(kind: Char): String = when (kind) { 'r' -> relationAll; 'S' -> "rwU"; 'n' -> "UC"; 'f' -> "X"; 'T', 'l' -> "U"; 'd' -> "CTc"; 'c' -> "arwx"; 'p' -> "sA"; 'F', 'V' -> "U"; else -> "" }

    fun grant(acl: List<AclEntry>, grantee: String, grantor: String, privs: String, withOption: Boolean): List<AclEntry> {
        val i = acl.indexOfFirst { it.grantee == grantee && it.grantor == grantor }
        if (i < 0) return acl + AclEntry(grantee, grantor, sorted(privs.toList()), if (withOption) sorted(privs.toList()) else "")
        val e = acl[i]
        return acl.toMutableList().also { it[i] = e.copy(privs = sorted((e.privs + privs).toList()), grantable = sorted((if (withOption) e.grantable + privs else e.grantable).toList())) }
    }

    /**
     * Takes [privs] (or only their grant option, when [optionOnly]) from what [grantor] gave [grantee]. A grantee who loses the right to pass a privilege on loses what it passed on, with CASCADE; otherwise
     * the server refuses: 2BP01 "dependent privileges exist".
     */
    fun revoke(acl0: List<AclEntry>, grantee: String, grantor: String, privs: String, optionOnly: Boolean, cascade: Boolean, owner: String): List<AclEntry> {
        var lost = ""
        var acl = acl0.mapNotNull { e ->
            if (e.grantee == grantee && e.grantor == grantor) {
                val np = if (optionOnly) e.privs else e.privs.filter { it !in privs }
                lost += e.grantable.filter { it in privs }
                if (np.isEmpty()) null else e.copy(privs = np, grantable = e.grantable.filter { it !in privs && it in np })
            } else e
        }
        if (lost.isNotEmpty() && grantee != owner) {
            val held = acl.filter { it.grantee == grantee || it.grantee == "" }.flatMap { it.grantable.toList() }.toSet()
            val really = lost.filter { it !in held }
            if (really.isNotEmpty()) {
                val deps = acl.filter { it.grantor == grantee && it.privs.any { c -> c in really } }
                if (deps.isNotEmpty()) {
                    if (!cascade) throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "dependent privileges exist").also { it.hint = "Use CASCADE to revoke them too." }
                    for (d in deps) acl = revoke(acl, d.grantee, d.grantor, d.privs.filter { it in really }, false, true, owner)
                }
            }
        }
        return acl
    }

    /** [acl] with [old] replaced by [new] as grantee and grantor, entries that become equal merged (what a change of owner does). */
    fun newOwner(acl: List<AclEntry>, old: String, new: String): List<AclEntry> {
        var out = emptyList<AclEntry>()
        for (e in acl) { val g = if (e.grantee == old) new else e.grantee; val r = if (e.grantor == old) new else e.grantor; out = grant(out, g, r, e.privs, false).let { x -> if (e.grantable.isNotEmpty()) grant(x, g, r, e.grantable, true) else x } }
        return out
    }

    /** Does an entry give [letter] to one of [who] (or to everybody)? With [option]: with the right to pass it on. */
    fun allows(acl: List<AclEntry>, who: Set<String>, letter: Char, option: Boolean = false): Boolean =
        acl.any { (it.grantee == "" || it.grantee in who) && letter in (if (option) it.grantable else it.privs) }

    /** The words the server uses in `invalid privilege type X for <noun>`, and the letters of each privilege name. */
    fun letterOf(kind: Char, name: String): Char? = when (kind) {
        'r' -> mapOf("select" to 'r', "insert" to 'a', "update" to 'w', "delete" to 'd', "truncate" to 'D', "references" to 'x', "trigger" to 't') + (if (PostgresVersion.default.isAtLeast17) mapOf("maintain" to 'm') else emptyMap())
        'c' -> mapOf("select" to 'r', "insert" to 'a', "update" to 'w', "references" to 'x')
        'S' -> mapOf("select" to 'r', "update" to 'w', "usage" to 'U')
        'n' -> mapOf("usage" to 'U', "create" to 'C')
        'f' -> mapOf("execute" to 'X')
        'T', 'l', 'F', 'V' -> mapOf("usage" to 'U')
        'd' -> mapOf("create" to 'C', "connect" to 'c', "temporary" to 'T', "temp" to 'T')
        'p' -> mapOf("set" to 's', "alter system" to 'A')
        else -> emptyMap()
    }[name.lowercase()]
}

/** A role's membership in another: who granted it and its options (`GRANT role TO member WITH ADMIN | INHERIT | SET`). */
internal data class Membership(val role: String, val member: String, val grantor: String, val admin: Boolean, val inherit: Boolean, val set: Boolean)

/** `ALTER DEFAULT PRIVILEGES`: what objects of [kind] (`r`, `S`, `f`, `T`, `n`) that [role] creates get, in [schema] or (null) everywhere. */
internal data class DefaultAcl(val role: String, val schema: String?, val kind: Char, val acl: List<AclEntry>)
