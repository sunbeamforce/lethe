// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/** A text search configuration made with `CREATE TEXT SEARCH CONFIGURATION`: it behaves as [base] (`simple` or `english`), or, with a null base, has no mappings and so keeps no tokens. */
internal class UserTsConfig(var schema: String, var name: String, var owner: String, val base: String?)

/** `CREATE`, `ALTER` and `DROP TEXT SEARCH CONFIGURATION` for configurations that copy `simple` or `english` or start empty. Their mappings cannot be changed yet. */
internal class UserTsConfigs(private val s: EngineSession) {
    private val db get() = s.db

    private fun exists(schema: String, name: String) = db.allTsConfigs().any { it.schema == schema && it.name == name }

    fun create(st: S.CreateTsConfig): Result {
        val schema = s.createSchemaOf(st.name)
        val o = st.options
        o.keys.firstOrNull { it != "copy" && it != "parser" }?.let { throw PgException(SqlState.SYNTAX_ERROR, "text search configuration parameter \"$it\" not recognized") }
        if (o.containsKey("copy") && o.containsKey("parser")) throw PgException(SqlState.SYNTAX_ERROR, "cannot specify both PARSER and COPY options")
        val base: String?
        if (o.containsKey("copy")) {
            val src = o.getValue("copy")
            base = TextSearch.config(src)          // names a configuration Lethe has, or says so
        } else if (o.containsKey("parser")) {
            val p = o.getValue("parser").removePrefix("pg_catalog.").lowercase()
            if (p != "default") throw PgException(SqlState.UNDEFINED_OBJECT, "text search parser \"${o.getValue("parser")}\" does not exist")
            base = null
        } else throw PgException(SqlState.SYNTAX_ERROR, "text search parser is required")
        if (exists(schema, st.name.name)) throw PgException(SqlState.UNIQUE_VIOLATION, "duplicate key value violates unique constraint \"pg_ts_config_cfgname_index\"")
        val c = UserTsConfig(schema, st.name.name, s.currentUserName(), base)
        db.addTsConfig(c); s.undo += { db.removeTsConfig(c) }
        return Result.Command("CREATE TEXT SEARCH CONFIGURATION")
    }

    fun lookup(n: QName): UserTsConfig? = s.userTsConfig(if (n.schema != null) n.schema + "." + n.name else n.name)

    fun alter(st: S.AlterTsConfig): Result {
        val c = lookup(st.name) ?: run {
            if (st.ifExists) return Result.Command("ALTER TEXT SEARCH CONFIGURATION")
            throw PgException(SqlState.UNDEFINED_OBJECT, "text search configuration \"${st.name.name}\" does not exist")
        }
        when (st.action) {
            "RENAME" -> {
                if (exists(c.schema, st.argument)) throw PgException("42710", "text search configuration \"${st.argument}\" already exists in schema \"${c.schema}\"")
                val old = c.name; c.name = st.argument; s.undo += { c.name = old }
            }
            "OWNER" -> {
                if (!(st.argument == s.userName || st.argument == "postgres" || db.roles.contains(st.argument))) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"${st.argument}\" does not exist")
                val old = c.owner; c.owner = st.argument; s.undo += { c.owner = old }
            }
            else -> {
                val new = s.schemaFor(st.argument)
                if (exists(new, c.name)) throw PgException("42710", "text search configuration \"${c.name}\" already exists in schema \"$new\"")
                val old = c.schema; c.schema = new; s.undo += { c.schema = old }
            }
        }
        return Result.Command("ALTER TEXT SEARCH CONFIGURATION")
    }

    fun drop(st: S.DropTsConfig): Result {
        for (n in st.names) {
            val c = lookup(n)
            if (c == null) {
                if (st.ifExists) continue
                if (n.name in TextSearch.configs) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "text search configuration \"${n.name}\" is built in and cannot be dropped here")
                throw PgException(SqlState.UNDEFINED_OBJECT, "text search configuration \"${n.name}\" does not exist")
            }
            db.removeTsConfig(c); s.undo += { db.addTsConfig(c) }
        }
        return Result.Command("DROP TEXT SEARCH CONFIGURATION")
    }
}
