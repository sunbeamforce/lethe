// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.registry.Registry
import com.sunbeamforce.lethe.engine.registry.RegistryRows
import com.sunbeamforce.lethe.engine.types.*
import java.util.concurrent.ConcurrentHashMap

/**
 * A catalog relation whose built-in rows come from the registry (ADR 0027) and whose other rows, the ones for objects users made, [userRows] supplies as maps of column name to
 * value. Columns and built-in rows are those of PostgreSQL's major (the JVM's profile), exactly: the registry carries every column with its type.
 */
internal class RegistryBackedRelation(override val name: String, private val userRows: (EngineSession, List<String>) -> List<Map<String, Any?>> = { _, _ -> emptyList() }) : Relation {
    override val schema: String get() = "pg_catalog"

    private val columnCache = ConcurrentHashMap<Int, List<Column>>()
    override val columns: List<Column> get() = columnCache.getOrPut(PostgresVersion.default.major) { RegistryTypes.columns(name, PostgresVersion.default.major) }

    override fun rows(session: EngineSession, snapshot: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Array<Any?>> {
        val major = PostgresVersion.default.major
        val names = columns.map { it.name }
        val builtin = RegistryTypes.rows(name, major)
        val user = userRows(session, names)
        if (user.isEmpty()) return builtin.map { it.clone() }
        val out = ArrayList<Array<Any?>>(builtin.size + user.size)
        for (r in builtin) out += r.clone()
        for (m in user) out += Array(names.size) { m[names[it]] }
        return out
    }
}

/** The registry's text rows read as typed values, once per relation and major, and the Lethe type that stands for each catalog column type. */
internal object RegistryTypes {
    private val typed = ConcurrentHashMap<Pair<String, Int>, List<Array<Any?>>>()
    private val functionNames = ConcurrentHashMap<Int, Map<Long, String>>()
    /** Column types that had no counterpart and were read as text (a test lists them). */
    val fallbacks: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun typeOf(pgType: String): PgType = when (pgType) {
        "oid" -> Oid; "name" -> Name; "text", "pg_node_tree", "\"char\"", "\"char\"[]x" -> Text
        "boolean" -> Bool; "smallint" -> Int2; "integer" -> Int4; "bigint" -> Int8; "real" -> Float4; "double precision" -> Float8
        "regproc" -> RegObjType.RegProc; "oidvector" -> VectorType.OidVector; "int2vector" -> VectorType.Int2Vector
        "oid[]" -> ArrayType(Oid); "text[]", "\"char\"[]" -> ArrayType(Text); "aclitem[]" -> ArrayType(AclItem); "smallint[]" -> ArrayType(Int2)
        "bytea" -> Bytea; "timestamp with time zone" -> Timestamptz; "pg_lsn" -> Text
        else -> { fallbacks += pgType; Text }
    }

    fun columns(relation: String, major: Int): List<Column> {
        val r = Registry.rows(relation, major)
        return r.columns.indices.map { Column(r.columns[it], typeOf(r.types[it]), false, null) }
    }

    /** How `regproc` writes a function: its name, or `schema.name` when other functions share the name (then a bare name would not find it). */
    private fun functionName(major: Int, oid: Long): String? = functionNames.getOrPut(major) {
        val p = Registry.rows("pg_proc", major); val o = p.column("oid"); val n = p.column("proname"); val ns = p.column("pronamespace")
        val counts = p.rows.groupingBy { it[n] }.eachCount()
        p.rows.associate { r -> val name = r[n]!!
            r[o]!!.toLong() to if (counts[name]!! > 1) (if (r[ns] == "11") "pg_catalog" else "information_schema") + "." + name else name }
    }[oid]

    fun rows(relation: String, major: Int): List<Array<Any?>> = typed.getOrPut(relation to major) {
        val r: RegistryRows = Registry.rows(relation, major)
        val types = r.types.map { typeOf(it) }
        val session = Session.DEFAULT
        r.rows.map { raw ->
            Array<Any?>(raw.size) { i ->
                val v = raw[i] ?: return@Array null
                val t = types[i]
                if (t === RegObjType.RegProc) { val oid = v.toLong(); PgReg(oid, if (oid == 0L) "-" else functionName(major, oid) ?: v) } else t.parse(v, session)
            }
        }
    }
}
