// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/** `CREATE COLLATION`, `ALTER COLLATION` and `DROP COLLATION`: a collation is a name for one of the orderings Lethe has, byte order (`C`, `POSIX`) or the default `en_US` order. */
internal class UserCollations(private val s: EngineSession, private val ddl: Ddl) {
    private val db get() = s.db

    private fun exists(schema: String, name: String) = db.allCollations().any { it.schema == schema && it.name == name }

    fun create(st: S.CreateCollation): Result {
        val schema = s.createSchemaOf(st.name)
        val o = st.options
        if (o.containsKey("\u0000duplicate")) throw PgException(SqlState.SYNTAX_ERROR, "conflicting or redundant options")
        val unknown = o.keys - setOf("provider", "locale", "lc_collate", "lc_ctype", "deterministic", "version", "rules")
        unknown.firstOrNull()?.let { throw PgException(SqlState.SYNTAX_ERROR, "collation attribute \"$it\" not recognized") }
        val provider: Char
        val collate: String; val ctype: String; val encoding: Int
        if (st.from != null) {
            if (o.isNotEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "conflicting or redundant options")
            val src = Collations.canonical(st.from!!.let { if (it.schema != null) it.schema + "." + it.name else it.name })
                ?: throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${st.from!!.name}\" for encoding \"UTF8\" does not exist")
            val user = s.userCollation(st.from!!.let { if (it.schema != null) it.schema + "." + it.name else it.name })
            if (user != null) { provider = user.provider; collate = user.collate; ctype = user.ctype; encoding = user.encoding }
            else { provider = 'c'; collate = if (src == "POSIX") "POSIX" else if (src.startsWith("en_US")) "en_US.utf8" else "C"; ctype = collate; encoding = if (src.startsWith("en_US")) 6 else -1 }
        } else {
            val providerText = o["provider"]?.lowercase()
            provider = when (providerText) { null, "libc" -> 'c'; "icu", "builtin" -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "collation provider \"$providerText\" is not supported yet"); else -> throw PgException("42P17", "unrecognized collation provider: ${o["provider"]}") }
            if (o.containsKey("locale") && (o.containsKey("lc_collate") || o.containsKey("lc_ctype"))) throw PgException(SqlState.SYNTAX_ERROR, "conflicting or redundant options")
            collate = o["locale"] ?: o["lc_collate"] ?: throw PgException("42P17", "parameter \"lc_collate\" must be specified")
            ctype = o["locale"] ?: o["lc_ctype"] ?: throw PgException("42P17", "parameter \"lc_ctype\" must be specified")
            for (l in listOf(collate, ctype)) if (baseOf(l) == null) throw PgException("22023", "could not create locale \"$l\": No such file or directory")
            if (o["deterministic"] == "false") throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "nondeterministic collations are not supported for this provider")
            encoding = 6
        }
        if (exists(schema, st.name.name)) {
            if (st.ifNotExists) return Result.Command("CREATE COLLATION")
            throw PgException("42710", "collation \"${st.name.name}\" for encoding \"UTF8\" already exists")
        }
        if (o.containsKey("version") && s.engine.version.major >= 18) throw PgException("XX000", "collation \"${st.name.name}\" has no actual version, but a version was recorded")          // 18 checks it
        val c = UserCollation(schema, st.name.name, s.currentUserName(), provider, collate, ctype, encoding, baseOf(collate) ?: "C", o["version"])
        db.addCollation(c); s.undo += { db.removeCollation(c) }
        return Result.Command("CREATE COLLATION")
    }

    /** The ordering a locale name stands for: byte order for `C` and `POSIX`, the default order for the `en_US` family; null for a locale Lethe does not have. */
    private fun baseOf(locale: String): String? = when {
        locale == "C" || locale == "POSIX" -> "C"
        locale == "en_US" || locale == "en_US.utf8" || locale == "en_US.UTF-8" || locale == "en_US.utf-8" -> "en_US"
        else -> null
    }

    private fun lookup(n: QName): UserCollation? = s.userCollation(if (n.schema != null) n.schema + "." + n.name else n.name)

    fun alter(st: S.AlterCollation): Result {
        val c = lookup(st.name) ?: run {
            if (st.ifExists) return Result.Command("ALTER COLLATION")
            if (Collations.canonical(st.name.name) != null) throw PgException("42501", "must be owner of collation ${st.name.name}")
            throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${st.name.name}\" for encoding \"UTF8\" does not exist")
        }
        when (st.action) {
            "RENAME" -> {
                val new = st.argument!!
                if (exists(c.schema, new)) throw PgException("42710", "collation \"$new\" for encoding \"UTF8\" already exists in schema \"${c.schema}\"")
                renameUses(c.name, new); val old = c.name; c.name = new; s.undo += { c.name = old; renameUses(new, old) }
            }
            "OWNER" -> {
                val new = st.argument!!
                if (!(new == s.userName || new == "postgres" || db.roles.contains(new))) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$new\" does not exist")
                val old = c.owner; c.owner = new; s.undo += { c.owner = old }
            }
            else -> {
                val new = s.schemaFor(st.argument!!)
                if (exists(new, c.name)) throw PgException("42710", "collation \"${c.name}\" for encoding \"UTF8\" already exists in schema \"$new\"")
                val old = c.schema; c.schema = new; s.undo += { c.schema = old }
            }
        }
        return Result.Command("ALTER COLLATION")
    }

    /** Columns keep the name of their collation, so a rename of the collation is a rename in them. */
    private fun renameUses(from: String, to: String) {
        for (t in db.allTables()) if (t.columns.any { it.collation == from }) {
            val before = t.columns; t.columns = t.columns.map { if (it.collation == from) it.copy(collation = to) else it }; s.undo += { t.columns = before }
        }
    }

    fun drop(st: S.DropCollation): Result {
        for (n in st.names) {
            val c = lookup(n)
            if (c == null) {
                if (st.ifExists) continue
                throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${n.name}\" for encoding \"UTF8\" does not exist")
            }
            val users = db.allTables().flatMap { t -> t.columns.filter { it.collation == c.name }.map { t to it } }
            if (users.isNotEmpty() && !st.cascade) throw PgException("2BP01", "cannot drop collation ${c.name} because other objects depend on it")
                .withDetail("column ${users.first().second.name} of table ${users.first().first.name} depends on collation ${c.name}").also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for ((t, col) in users) ddl.dropColumn(t, S.AlterCommand.DropColumn(col.name, false, true))
            db.removeCollation(c); s.undo += { db.addCollation(c) }
        }
        return Result.Command("DROP COLLATION")
    }
}
