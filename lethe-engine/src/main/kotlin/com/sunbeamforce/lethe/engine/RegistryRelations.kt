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
        val user = userRows(session, names) + session.db.extensionBases.entries.sortedBy { it.value }.flatMap { (ext, base) -> ExtensionRows.rows(ext, name, major, base) }
        if (user.isEmpty()) return builtin.map { it.clone() }
        val out = ArrayList<Array<Any?>>(builtin.size + user.size)
        for (r in builtin) out += r.clone()
        val types = columns.map { it.type }
        for (m in user) out += Array(names.size) { fit(m[names[it]], types[it]) }
        return out
    }

    /** A number the legacy sources built as another width, in the width of the column (a smallint column holds a Short). */
    private fun fit(v: Any?, type: PgType): Any? = if (v !is Number) v else when (type) {
        Int2 -> v.toShort(); Int4 -> v.toInt(); Int8, Oid, Xid -> v.toLong(); else -> v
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
        "xid" -> Xid; "anyarray" -> Text; "bytea" -> Bytea; "timestamp with time zone" -> Timestamptz; "pg_lsn" -> Text
        else -> { fallbacks += pgType; Text }
    }

    fun columns(relation: String, major: Int): List<Column> {
        val r = Registry.rows(relation, major)
        return r.columns.indices.map { Column(r.columns[it], typeOf(r.types[it]), false, null) }
    }

    /** How `regproc` writes a function: its name, or `schema.name` when other functions share the name (then a bare name would not find it). */
    internal fun functionName(major: Int, oid: Long): String? = functionNames.getOrPut(major) {
        val p = Registry.rows("pg_proc", major); val o = p.column("oid"); val n = p.column("proname"); val ns = p.column("pronamespace")
        val counts = p.rows.groupingBy { it[n] }.eachCount()
        p.rows.associate { r -> val name = r[n]!!
            r[o]!!.toLong() to if (counts[name]!! > 1) (if (r[ns] == "11") "pg_catalog" else "information_schema") + "." + name else name }
    }[oid]

    /** A built-in function as the registry has it, by column name. */
    class BuiltinFunction(val columns: Map<String, String?>) { fun text(c: String): String? = columns[c]; val oid: Long get() = columns.getValue("oid")!!.toLong(); val name: String get() = columns.getValue("proname")!! }

    private val functionIndex = ConcurrentHashMap<Int, Pair<Map<String, List<BuiltinFunction>>, Map<Long, BuiltinFunction>>>()
    private fun functions(major: Int) = functionIndex.getOrPut(major) {
        val p = Registry.rows("pg_proc", major)
        val all = p.rows.map { r -> BuiltinFunction(p.columns.indices.associate { p.columns[it] to r[it] }) }
        all.groupBy { it.name } to all.associateBy { it.oid }
    }
    fun functionsNamed(major: Int, name: String): List<BuiltinFunction> = functions(major).first[name].orEmpty()
    fun functionByOid(major: Int, oid: Long): BuiltinFunction? = functions(major).second[oid]

    private val typeIndex = ConcurrentHashMap<Int, Map<String, Long>>()
    /** The oid of a built-in type by its catalog name (`int4`, `_int4`, `pg_node_tree`), or null. */
    fun typeOidByName(major: Int, name: String): Long? = typeIndex.getOrPut(major) {
        val t = Registry.rows("pg_type", major); val o = t.column("oid"); val n = t.column("typname"); val ns = t.column("typnamespace")
        t.rows.filter { it[ns] == "11" }.associate { it[n]!! to it[o]!!.toLong() }
    }[name]

    /** A built-in type as `format_type` writes it. */
    fun typeName(major: Int, id: Long): String {
        Functions.formatType(id.toInt(), -1).takeIf { it != "unknown" && !it.startsWith("unknown[") }?.let { return it }
        val t = Registry.rows("pg_type", major)
        val row = t.rows.firstOrNull { it[t.column("oid")]!!.toLong() == id } ?: return id.toString()
        val elem = row[t.column("typelem")]!!.toLong(); val name = row[t.column("typname")]!!
        return if (name.startsWith("_") && elem != 0L) typeName(major, elem) + "[]" else name
    }

    /** The name of a built-in type's output function, by the type's oid. */
    fun typeOutput(major: Int, typeOid: Long): String? {
        val t = Registry.rows("pg_type", major); val o = t.column("oid"); val out = t.column("typoutput")
        val row = t.rows.firstOrNull { it[o]!!.toLong() == typeOid } ?: return null
        return functionByOid(major, row[out]!!.toLong())?.name
    }

    private val alignments = ConcurrentHashMap<Int, Map<Long, Pair<String, String>>>()
    /** `typalign` and `typstorage` of a built-in type, by oid. */
    fun alignAndStorage(major: Int, typeOid: Long): Pair<String, String>? = alignments.getOrPut(major) {
        val t = Registry.rows("pg_type", major); val o = t.column("oid"); val a = t.column("typalign"); val st = t.column("typstorage")
        t.rows.associate { it[o]!!.toLong() to (it[a]!! to it[st]!!) }
    }[typeOid]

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
