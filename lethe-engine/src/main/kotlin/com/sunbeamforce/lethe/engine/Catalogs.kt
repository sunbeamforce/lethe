// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.registry.Registry
import com.sunbeamforce.lethe.engine.types.*

/**
 * The `pg_catalog` and `information_schema` relations the engine serves, as virtual relations over its own state. M1.6 grows this list in
 * the order the captured client traffic needs it. Columns are the Postgres ones clients read; object ids are allocated by [Database.oidOf].
 */
/** `datcollate` and `datctype`: the default text collation (ADR 0023), as the server names it. */
private val dbCollate: String get() = if (TextCollation.isBytewise(null)) "C" else "en_US.utf8"

internal object Catalogs {
    private val nameColumns = setOf("relname", "attname", "nspname", "typname", "conname", "rolname", "datname", "amname", "proname")
    private val aclArr = ArrayType(AclItem)
    private fun aclText(a: List<AclEntry>?): Any? = a?.map { it.toString() }
    private fun col(name: String, type: PgType = if (name in nameColumns) Name else Text) = Column(name, type, false, null)
    private val oid = Oid
    private val int2vec = ArrayType(Int2)
    private val oidVec = ArrayType(Oid)
    private val int2vector = VectorType.Int2Vector
    private val oidvector = VectorType.OidVector

    private const val PG_CATALOG = 11L
    private const val PUBLIC = 2200L
    private const val INFO_SCHEMA = 13000L

    fun namespaceOid(name: String): Long = when (name) { "pg_catalog" -> PG_CATALOG; "public" -> PUBLIC; "information_schema" -> INFO_SCHEMA; else -> 16384L + (name.hashCode().toLong() and 0xFFFF) }

    // ---- pg_type ---------------------------------------------------------------------------------------------------------------------

    private class TypeRow(val oid: Int, val name: String, val len: Int, val category: Char, val elem: Int = 0, val array: Int = 0, val byVal: Boolean = false, val input: String = name + "in")

    private val builtinTypes: List<TypeRow> = listOf(
        TypeRow(16, "bool", 1, 'B', array = 1000, byVal = true), TypeRow(17, "bytea", -1, 'U', array = 1001), TypeRow(18, "char", 1, 'Z', byVal = true), TypeRow(19, "name", 64, 'S'),
        TypeRow(20, "int8", 8, 'N', array = 1016, byVal = true), TypeRow(21, "int2", 2, 'N', array = 1005, byVal = true), TypeRow(23, "int4", 4, 'N', array = 1007, byVal = true),
        TypeRow(25, "text", -1, 'S', array = 1009), TypeRow(26, "oid", 4, 'N', array = 1028, byVal = true), TypeRow(700, "float4", 4, 'N', array = 1021, byVal = true), TypeRow(701, "float8", 8, 'N', array = 1022, byVal = true),
        TypeRow(705, "unknown", -2, 'X'), TypeRow(1033, "aclitem", 12, 'U', array = 1034), TypeRow(114, "json", -1, 'U', array = 199), TypeRow(2249, "record", -1, 'P', array = 2287), TypeRow(3904, "int4range", -1, 'R', array = 3905), TypeRow(3906, "numrange", -1, 'R', array = 3907), TypeRow(3908, "tsrange", -1, 'R', array = 3909), TypeRow(3910, "tstzrange", -1, 'R', array = 3911), TypeRow(3912, "daterange", -1, 'R', array = 3913), TypeRow(3926, "int8range", -1, 'R', array = 3927), TypeRow(4451, "int4multirange", -1, 'M', array = 6150), TypeRow(4532, "nummultirange", -1, 'M', array = 6151), TypeRow(4533, "tsmultirange", -1, 'M', array = 6152), TypeRow(4534, "tstzmultirange", -1, 'M', array = 6153), TypeRow(4535, "datemultirange", -1, 'M', array = 6155), TypeRow(4536, "int8multirange", -1, 'M', array = 6157), TypeRow(3220, "pg_lsn", 8, 'U', array = 3221, byVal = true), TypeRow(28, "xid", 4, 'U', array = 1011, byVal = true), TypeRow(5069, "xid8", 8, 'U', array = 271, byVal = true), TypeRow(5038, "pg_snapshot", -1, 'U', array = 5039), TypeRow(2970, "txid_snapshot", -1, 'U', array = 2949), TypeRow(142, "xml", -1, 'U', array = 143), TypeRow(600, "point", 16, 'G', array = 1017), TypeRow(601, "lseg", 32, 'G', array = 1018), TypeRow(603, "box", 32, 'G', array = 1020), TypeRow(628, "line", 24, 'G', array = 629), TypeRow(718, "circle", 24, 'G', array = 719), TypeRow(602, "path", -1, 'G', array = 1019), TypeRow(604, "polygon", -1, 'G', array = 1027), TypeRow(2206, "regtype", 4, 'N', array = 2211, byVal = true), TypeRow(4089, "regnamespace", 4, 'N', array = 4090, byVal = true), TypeRow(4191, "regcollation", 4, 'N', array = 4192, byVal = true), TypeRow(3769, "regdictionary", 4, 'N', array = 3770, byVal = true), TypeRow(4096, "regrole", 4, 'N', array = 4097, byVal = true), TypeRow(24, "regproc", 4, 'N', array = 1008, byVal = true), TypeRow(2202, "regprocedure", 4, 'N', array = 2207, byVal = true), TypeRow(2203, "regoper", 4, 'N', array = 2208, byVal = true), TypeRow(2204, "regoperator", 4, 'N', array = 2209, byVal = true), TypeRow(790, "money", 8, 'N', array = 791, byVal = true), TypeRow(1266, "timetz", 12, 'D', array = 1270), TypeRow(1560, "bit", -1, 'V', array = 1561), TypeRow(1562, "varbit", -1, 'V', array = 1563), TypeRow(869, "inet", -1, 'I', array = 1041), TypeRow(650, "cidr", -1, 'I', array = 651), TypeRow(829, "macaddr", 6, 'U', array = 1040), TypeRow(774, "macaddr8", 8, 'U', array = 775), TypeRow(1042, "bpchar", -1, 'S', array = 1014), TypeRow(1043, "varchar", -1, 'S', array = 1015), TypeRow(1082, "date", 4, 'D', array = 1182, byVal = true),
        TypeRow(1083, "time", 8, 'D', array = 1183, byVal = true), TypeRow(1114, "timestamp", 8, 'D', array = 1115, byVal = true), TypeRow(1184, "timestamptz", 8, 'D', array = 1185, byVal = true),
        TypeRow(1186, "interval", 16, 'T', array = 1187), TypeRow(1700, "numeric", -1, 'N', array = 1231), TypeRow(2205, "regclass", 4, 'N', byVal = true), TypeRow(2950, "uuid", 16, 'U', array = 2951),
        TypeRow(3802, "jsonb", -1, 'U', array = 3807), TypeRow(4072, "jsonpath", -1, 'U', array = 4073), TypeRow(1790, "refcursor", -1, 'U', array = 2201), TypeRow(3614, "tsvector", -1, 'U', array = 3643), TypeRow(3615, "tsquery", -1, 'U', array = 3645), TypeRow(3734, "regconfig", 4, 'N', array = 3735, byVal = true), TypeRow(114, "json", -1, 'U', array = 199), TypeRow(2249, "record", -1, 'P'), TypeRow(2278, "void", 4, 'P', byVal = true),
    )

    private val typeRows: List<Array<Any?>> by lazy {
        val base = builtinTypes.map { t ->
            arrayOf<Any?>(t.oid.toLong(), t.name, PG_CATALOG, 10L, t.len.toShort(), t.byVal, if (t.category == 'R') "r" else if (t.category == 'M') "m" else if (t.category == 'P') "p" else "b", (if (t.category == 'M') "R" else t.category.toString()), false, true, ",", 0L, t.elem.toLong(), t.array.toLong(), t.input, t.name + "out", false, 0L, -1, 0, 0L)
        }
        val arrays = builtinTypes.filter { it.array != 0 }.map { t ->
            arrayOf<Any?>(t.array.toLong(), "_" + t.name, PG_CATALOG, 10L, (-1).toShort(), false, "b", "A", false, true, ",", 0L, t.oid.toLong(), 0L, "array_in", "array_out", false, 0L, -1, 0, 0L)
        }
        base + arrays
    }

    /** The columns the old pg_type rows had, in their order: the user and extension rows below are written positionally. */
    private val typeRowColumns = listOf("oid", "typname", "typnamespace", "typowner", "typlen", "typbyval", "typtype", "typcategory", "typispreferred", "typisdefined", "typdelim", "typrelid", "typelem", "typarray", "typinput", "typoutput",
        "typnotnull", "typbasetype", "typtypmod", "typndims", "typcollation", "typacl")

    private fun userTypeRows(s: EngineSession): List<Array<Any?>> {
        val base = withTypeAcls(s, s.db.allEnums().flatMap { e -> listOf(
            arrayOf<Any?>(e.oid.toLong(), e.name, namespaceOid(e.schema), ownerOid(s, e.owner), 4.toShort(), true, "e", "E", false, true, ",", 0L, 0L, e.arrayOid.toLong(), "enum_in", "enum_out", false, 0L, -1, 0, 0L),
            arrayOf<Any?>(e.arrayOid.toLong(), "_" + e.name, namespaceOid(e.schema), ownerOid(s, e.owner), (-1).toShort(), false, "b", "A", false, true, ",", 0L, e.oid.toLong(), 0L, "array_in", "array_out", false, 0L, -1, 0, 0L)) } +
        s.db.allDomains().map { d -> arrayOf<Any?>(d.domainOid.toLong(), d.name, namespaceOid(d.schema), ownerOid(s, d.owner), d.typlen.toShort(), d.typlen in 1..8, "d", typeCategory(d.base), false, true, ",", 0L, 0L, s.db.oidOf(Pair(d, "array")), "domain_in", "domain_out", d.notNull, typeOidOf(d.base).toLong(), -1, 0, 0L) })

        val composites = s.db.allComposites().flatMap { c ->
            val oid = s.db.oidOf(c); val array = s.db.oidOf(Pair(c, "array")); val ns = namespaceOid(c.schema)
            listOf(arrayOf<Any?>(oid, c.typeName, ns, 10L, (-1).toShort(), false, "c", "C", false, true, ",", s.db.oidOf(Pair(c, "relation")), 0L, array, "record_in", "record_out", false, 0L, -1, 0, 0L, null),
                arrayOf<Any?>(array, "_" + c.typeName, ns, 10L, (-1).toShort(), false, "b", "A", false, true, ",", 0L, oid, 0L, "array_in", "array_out", false, 0L, -1, 0, 0L, null))
        }
        val ranges = s.db.allCustomRanges().flatMap { r ->
            val ns = namespaceOid(r.schema); val m = r.multirange
            listOf(arrayOf<Any?>(r.oid.toLong(), r.name, ns, 10L, (-1).toShort(), false, "r", "R", false, true, ",", 0L, 0L, r.arrayOid.toLong(), "range_in", "range_out", false, 0L, -1, 0, 0L, null),
                arrayOf<Any?>(r.arrayOid.toLong(), "_" + r.name, ns, 10L, (-1).toShort(), false, "b", "A", false, true, ",", 0L, r.oid.toLong(), 0L, "array_in", "array_out", false, 0L, -1, 0, 0L, null),
                arrayOf<Any?>(m.oid.toLong(), m.name, ns, 10L, (-1).toShort(), false, "m", "R", false, true, ",", 0L, 0L, m.arrayOid.toLong(), "multirange_in", "multirange_out", false, 0L, -1, 0, 0L, null),
                arrayOf<Any?>(m.arrayOid.toLong(), "_" + m.name, ns, 10L, (-1).toShort(), false, "b", "A", false, true, ",", 0L, m.oid.toLong(), 0L, "array_in", "array_out", false, 0L, -1, 0, 0L, null))
        }
        val domainArrays = s.db.allDomains().map { d ->
            arrayOf<Any?>(s.db.oidOf(Pair(d, "array")), "_" + d.name, namespaceOid(d.schema), ownerOid(s, d.owner), (-1).toShort(), false, "b", "A", false, true, ",", 0L, d.domainOid.toLong(), 0L, "array_in", "array_out", false, 0L, -1, 0, 0L, null)
        }
        return base + composites + ranges + domainArrays
    }

    /** The types: PostgreSQL's built-in ones from the registry, and the extension, enum, domain, composite and range types of the database. */
    private val types = RegistryBackedRelation("pg_type") { s, _ ->
        val compositeOids = s.db.allComposites().map { s.db.oidOf(it) }.toSet()
        userTypeRows(s).map { r ->
            val m = HashMap<String, Any?>()
            for ((i, n) in typeRowColumns.withIndex()) m[n] = r.getOrNull(i)
            for (n in listOf("typinput", "typoutput")) m[n] = builtinProc(m[n] as String)          // array_in, enum_out, record_in...: the real function when it is a built-in one
            if (m["typtype"] == "d") RegistryTypes.typeOutput(PostgresVersion.default.major, m["typbasetype"] as Long)?.let { m["typoutput"] = PgReg(0L, it) }          // a domain writes its values with its base type's output function
            val kind = m["typtype"] as String; val array = m["typcategory"] == "A"
            m["typsubscript"] = if (array) builtinProc("array_subscript_handler") else PgReg(0L, "-"); m["typreceive"] = PgReg(0L, "-"); m["typsend"] = PgReg(0L, "-"); m["typmodin"] = PgReg(0L, "-"); m["typmodout"] = PgReg(0L, "-"); m["typanalyze"] = PgReg(0L, "-")
            val alignOf = RegistryTypes.alignAndStorage(PostgresVersion.default.major, ((if (kind == "d") m["typbasetype"] else m["typelem"]) as? Long) ?: 0L)
            when (kind) {
                "c" -> { m["typalign"] = "d"; m["typstorage"] = "x" }
                "e" -> { m["typalign"] = "i"; m["typstorage"] = "p" }
                "d" -> { m["typalign"] = alignOf?.first ?: "i"; m["typstorage"] = alignOf?.second ?: "x" }
                else -> { m["typalign"] = if (array && (alignOf?.first == "d" || m["typelem"] in compositeOids)) "d" else "i"; m["typstorage"] = "x" }
            }
            m
        }
    }

    /** Adds the `typacl` column: the access list of each enum and domain, null for every other type. */
    private fun withTypeAcls(s: EngineSession, rows: List<Array<Any?>>): List<Array<Any?>> {
        val acls = HashMap<Long, Any?>()
        for (e in s.db.allEnums()) { acls[e.oid.toLong()] = aclText(e.acl) }
        for (d in s.db.allDomains()) acls[d.domainOid.toLong()] = aclText(d.acl)
        return rows.map { r -> val x = r.copyOf(r.size + 1); x[r.size] = acls[r[0] as Long]; x }
    }

    private fun typeCategory(t: PgType): String = builtinTypes.firstOrNull { it.oid == t.oid }?.category?.toString() ?: "U"

    private val pgEnum = VirtualRelation("pg_catalog", "pg_enum", listOf(col("oid", oid), col("enumtypid", oid), col("enumsortorder", Float8), col("enumlabel", Name))) { s ->
        s.db.allEnums().flatMap { e -> e.labels.mapIndexed { i, l -> arrayOf<Any?>(s.db.oidOf(Pair(e, l)), e.oid.toLong(), (i + 1).toDouble(), l) } }
    }

    // ---- pg_class, pg_attribute, pg_index, pg_attrdef, pg_constraint ------------------------------------------------------------------

    private fun relOid(s: EngineSession, t: Table) = s.db.oidOf(t)
    private fun idxOid(s: EngineSession, c: UniqueConstraint) = s.db.oidOf(c)

    private class Indexed(val table: Table, val name: String, val cols: List<Int>, val unique: Boolean, val primary: Boolean, val constraint: UniqueConstraint?, val exclusion: ExclusionConstraint? = null)

    private fun indexes(s: EngineSession): List<Indexed> = s.db.allTables().flatMap { t ->
        t.constraints.map { Indexed(t, it.name, it.columns, true, it.primary, it) } + t.plainIndexes.map { (n, cols) -> Indexed(t, n, cols, false, false, null) } +
            t.exclusions.map { ex -> Indexed(t, ex.name, ex.elements.map { e -> (e.expr as? com.sunbeamforce.lethe.sql.Expr.ColumnRef)?.let { c -> t.columnIndex(c.name) } ?: -1 }, false, false, null, ex) }
    }

    /** The oids `pg_class` gives the indexes of [t] (for `pg_locks`, which lists the locks on a table's indexes beside the table's own). */
    internal fun indexOidsOf(s: EngineSession, t: Table): List<Long> =
        (t.constraints.map { idxOid(s, it) } + t.plainIndexes.entries.map { s.db.oidOf(it) } + t.exclusions.map { s.db.oidOf(Pair(it, "index")) })

    /** The table and index name behind an index oid, or null. */
    internal fun indexByOid(s: EngineSession, oid: Long): Pair<Table, String>? {
        for (t in s.db.allTables()) {
            t.constraints.firstOrNull { idxOid(s, it) == oid }?.let { return t to it.name }
            t.plainIndexes.entries.firstOrNull { s.db.oidOf(it) == oid }?.let { return t to it.key }
            t.exclusions.firstOrNull { s.db.oidOf(Pair(it, "index")) == oid }?.let { return t to it.name }
        }
        return null
    }

    private fun indexOid(s: EngineSession, ix: Indexed): Long = ix.exclusion?.let { s.db.oidOf(Pair(it, "index")) } ?: ix.constraint?.let { idxOid(s, it) } ?: s.db.oidOf(ix.table.plainIndexes.entries.first { it.key == ix.name })

    internal fun typeOidOf(t: PgType): Long = when (t) {
        is VectorType -> t.oid.toLong()
        is ArrayType -> ArrayType.arrayOid(t.element).toLong()
        is VarcharType -> 1043; is CharType -> 1042; is NumericType -> 1700
        else -> t.oid
    }.toLong()

    private fun typmodOf(t: PgType): Int = when (t) {
        is VarcharType -> t.limit?.plus(4) ?: -1
        is BitType -> t.limit ?: -1
        is VarbitType -> t.limit ?: -1
        is CharType -> t.limit?.plus(4) ?: -1
        is NumericType -> t.precision.let { p -> if (p == null) -1 else ((p shl 16) or (t.scale ?: 0)) + 4 }
        else -> -1
    }

    /** A relation that was written positionally: [source] gives rows in the order of [oldNames]; they are named, typed as the registry types the columns, and added after the registry's built-in rows. */
    private fun legacyBacked(name: String, oldNames: List<String>, source: (EngineSession) -> List<Array<Any?>>) = RegistryBackedRelation(name) { s, _ ->
        source(s).map { r -> oldNames.indices.associate { i -> oldNames[i] to r.getOrNull(i).let { v -> if (v is Int && oldNames[i] in xidColumns) v.toLong() else v } } + mapOf("relallfrozen" to 0, "conenforced" to true, "conperiod" to false) }
    }
    private val xidColumns = setOf("relfrozenxid", "relminmxid")

    private val classes = legacyBacked("pg_class", listOf("oid", "relname", "relnamespace", "reltype", "reloftype", "relowner", "relam", "relfilenode", "reltablespace", "relpages", "reltuples", "relallvisible", "reltoastrelid", "relhasindex", "relisshared", "relpersistence", "relkind", "relnatts", "relchecks", "relhasrules", "relhastriggers", "relhassubclass", "relrowsecurity", "relforcerowsecurity", "relispopulated", "relreplident", "relispartition", "relrewrite", "relfrozenxid", "relminmxid", "relacl", "reloptions", "relpartbound")) { s ->
        val out = ArrayList<Array<Any?>>()
        val referenced = s.db.allTables().flatMap { it.foreignKeys }.map { it.refTable }.toSet()     // the server keeps internal triggers on the referenced table too
        for (t in s.db.allTables()) out += arrayOf<Any?>(relOid(s, t), t.name, namespaceOid(t.schema), 0L, 0L, ownerOid(s, t.owner), if (t.partitionKey != null || t.foreignServer != null) 0L else 2L, 0L, 0L, if (t.foreignServer != null) 0 else t.relPages, if (t.foreignServer != null) -1f else t.relTuples, 0, 0L, t.constraints.isNotEmpty() || t.plainIndexes.isNotEmpty(), false, if (isTempSchema(t.schema)) "t" else if (t.unlogged) "u" else "p", if (t.matviewQuery != null) "m" else if (t.partitionKey != null) "p" else if (t.foreignServer != null) "f" else "r",
            t.attributeCount().toShort(), t.checks.size.toShort(), false, t.foreignKeys.isNotEmpty() || t.triggers.isNotEmpty() || referenced.contains(t), t.partitions.isNotEmpty() || t.inheritChildren.isNotEmpty(), t.rowSecurity, t.forceRowSecurity, true, if (t.foreignServer != null) "n" else t.replicaIdentity.toString(), t.partitionParent != null, 0L, 0, 0, aclText(t.acl), null, t.partitionBound?.let { Partitions.describe(t.partitionParent!!, it) })
        for (v in s.db.allViews()) out += arrayOf<Any?>(s.db.oidOf(v), v.name, namespaceOid(v.schema), 0L, 0L, ownerOid(s, v.owner), 2L, 0L, 0L, 0, 0f, 0, 0L, false, false, if (isTempSchema(v.schema)) "t" else "p", "v",
            v.columns.size.toShort(), 0.toShort(), false, false, false, false, false, true, "n", false, 0L, 0, 0, aclText(v.acl), null, null)
        for (c in s.db.allComposites()) out += arrayOf<Any?>(s.db.oidOf(Pair(c, "relation")), c.typeName, namespaceOid(c.schema), s.db.oidOf(c), 0L, 10L, 0L, 0L, 0L, 0, 0f, 0, 0L, false, false, "p", "c",
            c.fields.size.toShort(), 0.toShort(), false, false, false, false, false, true, "n", false, 0L, 0, 0, null, null, null)
        val unloggedSeqs = s.db.allTables().filter { it.unlogged }.flatMap { it.ownedSequences }.toSet()
        for ((schema, q) in s.db.allSequences()) out += arrayOf<Any?>(s.db.oidOf(q), q.name, namespaceOid(schema), 0L, 0L, ownerOid(s, q.owner), 0L, 0L, 0L, 1, 1f, 0, 0L, false, false, if (isTempSchema(schema)) "t" else if (q in unloggedSeqs) "u" else "p", "S", 3.toShort(), 0.toShort(), false, false, false, false, false, true, "n", false, 0L, 0, 0, aclText(q.acl), null, null)
        for (ix in indexes(s)) out += arrayOf<Any?>(indexOid(s, ix), ix.name, namespaceOid(ix.table.schema), 0L, 0L, ownerOid(s, ix.table.owner), 403L, 0L, 0L, (ix.table.indexRel[ix.name]?.first ?: 1), (ix.table.indexRel[ix.name]?.second ?: 0f), 0, 0L, false, false, if (isTempSchema(ix.table.schema)) "t" else if (ix.table.unlogged) "u" else "p", "i", ix.cols.size.toShort(), 0.toShort(), false, false, false, false, false, true, "n", false, 0L, 0, 0, null, null, null)
        out
    }

    /** How many parents of [table] (inheritance parents and the partitioned table above a partition) have NOT NULL on [column]. */
    private fun parentsWithNotNull(table: Table, column: String): Int {
        val parents = listOfNotNull(table.partitionParent) + table.inheritParents
        return parents.count { parent -> parent.columns.any { it.name == column && it.notNull } }
    }

    private fun alignOf(typeOid: Long) = RegistryTypes.alignAndStorage(PostgresVersion.default.major, typeOid)?.first ?: "i"
    private fun storageOf(typeOid: Long) = RegistryTypes.alignAndStorage(PostgresVersion.default.major, typeOid)?.second ?: "p"

    private val attributes = legacyBacked("pg_attribute", listOf("attrelid", "attname", "atttypid", "attstattarget", "attlen", "attnum", "attndims", "attcacheoff", "atttypmod", "attbyval", "attalign", "attstorage", "attcompression", "attnotnull", "atthasdef", "atthasmissing", "attidentity", "attgenerated", "attisdropped", "attislocal", "attinhcount", "attcollation", "attacl", "attoptions", "attfdwoptions", "attmissingval")) { s ->
        val out = ArrayList<Array<Any?>>()
        val statTarget: Int? = if (s.engine.version.major >= 17) null else -1          // the default statistics target is NULL from 17 on
        for (t in s.db.allTables()) t.columns.forEachIndexed { i, c ->
            out += arrayOf<Any?>(relOid(s, t), c.name, c.domain?.domainOid?.toLong() ?: typeOidOf(c.type), statTarget, c.type.typlen.toShort(), t.attnum(i).toShort(), 0, -1, typmodOf(c.type), c.type.typlen in 1..8, alignOf(typeOidOf(c.type)), storageOf(typeOidOf(c.type)), "", c.notNull, c.default != null || c.generated != null, false,
                when (c.identity) { com.sunbeamforce.lethe.sql.Statement.IdentityKind.ALWAYS -> "a"; com.sunbeamforce.lethe.sql.Statement.IdentityKind.BY_DEFAULT -> "d"; null -> "" }, if (c.generated != null) "s" else "", false, c.name !in t.columnInheritedOnly, t.columnInhCount[c.name] ?: 0, if (TypeSupport.isTextLike(c.type)) Collations.oid(c.collation) else 0L, aclText(t.columnAcls[c.name]), null, optionStrings(t.columnForeignOptions[c.name].orEmpty()), null)
        }
        for (t in s.db.allTables()) for (gone in t.dropped) {
            val oid = typeOidOf(gone.type)
            out += arrayOf<Any?>(
                relOid(s, t), "........pg.dropped.${gone.attnum}........", 0L, statTarget, gone.type.typlen.toShort(), gone.attnum.toShort(), 0, -1, -1,
                gone.type.typlen in 1..8, alignOf(oid), storageOf(oid), "", false, false, false, "", "", true, gone.local, gone.inhCount,
                if (TypeSupport.isTextLike(gone.type)) Collations.oid(gone.collation) else 0L, null, null, null, null,
            )
        }
        for (comp in s.db.allComposites()) comp.fields.forEachIndexed { i, (n, ty) ->
            out += arrayOf<Any?>(s.db.oidOf(Pair(comp, "relation")), n, typeOidOf(ty), statTarget, ty.typlen.toShort(), (i + 1).toShort(), 0, -1, typmodOf(ty), ty.typlen in 1..8, alignOf(typeOidOf(ty)), storageOf(typeOidOf(ty)), "", false, false, false, "", "", false, true, 0,
                if (TypeSupport.isTextLike(ty)) 100L else 0L, null, null, null, null)
        }
        for (v in s.db.allViews()) v.columns.forEachIndexed { i, c ->
            out += arrayOf<Any?>(s.db.oidOf(v), c.name, typeOidOf(c.type), statTarget, c.type.typlen.toShort(), (i + 1).toShort(), 0, -1, typmodOf(c.type), c.type.typlen in 1..8, alignOf(typeOidOf(c.type)), storageOf(typeOidOf(c.type)), "", false, false, false, "", "", false, true, 0,
                if (TypeSupport.isTextLike(c.type)) 100L else 0L, aclText(v.columnAcls[c.name]), null, null, null)
        }
        for (ix in indexes(s)) ix.cols.forEachIndexed { i, ci ->
            if (ci < 0) return@forEachIndexed
            val c = ix.table.columns[ci]
            out += arrayOf<Any?>(indexOid(s, ix), c.name, typeOidOf(c.type), statTarget, c.type.typlen.toShort(), (i + 1).toShort(), 0, -1, typmodOf(c.type), false, alignOf(typeOidOf(c.type)), storageOf(typeOidOf(c.type)), "", false, false, false, "", "", false, true, 0, 0L, null, null, null, null)
        }
        out
    }

    private val attrdefs = VirtualRelation("pg_catalog", "pg_attrdef", listOf(col("oid", oid), col("adrelid", oid), col("adnum", Int2), col("adbin"))) { s ->
        s.db.allTables().flatMap { t -> t.columns.mapIndexedNotNull { i, c -> (c.default ?: c.generated)?.let { d -> arrayOf<Any?>(s.db.oidOf(Pair(t, c)), relOid(s, t), t.attnum(i).toShort(), Deparse.expr(d, c.type)) } } }
    }

    private val indexRel = legacyBacked("pg_index", listOf("indexrelid", "indrelid", "indnatts", "indnkeyatts", "indisunique", "indnullsnotdistinct", "indisprimary", "indisexclusion", "indimmediate", "indisclustered", "indisvalid", "indcheckxmin", "indisready", "indislive", "indisreplident", "indkey", "indcollation", "indclass", "indoption", "indexprs", "indpred")) { s ->
        indexes(s).map { ix ->
            arrayOf<Any?>(indexOid(s, ix), relOid(s, ix.table), ix.cols.size.toShort(), ix.cols.size.toShort(), ix.unique, false, ix.primary, ix.exclusion != null, true, false, true, false, true, true, ix.table.replicaIdentity == 'i' && ix.table.replicaIndex == ix.name,
                VectorType.of(ix.cols.map { ix.table.attnum(it).toShort() }), VectorType.of(ix.cols.map { 0L }), VectorType.of(ix.cols.map { 0L }), VectorType.of(ix.cols.map { 0.toShort() }), ix.constraint?.keyExprs?.let { "expr" }, ix.constraint?.where?.let { Deparse.expr(it) })
        }
    }

    private val constraints = legacyBacked("pg_constraint", listOf("oid", "conname", "connamespace", "contype", "condeferrable", "condeferred", "convalidated", "conrelid", "contypid", "conindid", "conparentid", "confrelid", "confupdtype", "confdeltype", "confmatchtype", "conislocal", "coninhcount", "connoinherit", "conkey", "confkey", "conpfeqop", "conppeqop", "conffeqop", "confdelsetcols", "conexclop", "conbin")) { s ->
        val out = ArrayList<Array<Any?>>()
        fun action(a: FkAction) = when (a) { FkAction.NO_ACTION -> "a"; FkAction.RESTRICT -> "r"; FkAction.CASCADE -> "c"; FkAction.SET_NULL -> "n"; FkAction.SET_DEFAULT -> "d" }
        for (d in s.db.allDomains()) for (ck in d.checks) out += arrayOf<Any?>(s.db.oidOf(ck), ck.name, namespaceOid(d.schema), "c", false, false, true, 0L, d.domainOid.toLong(), 0L, 0L, 0L, " ", " ", " ", true, 0, true,
            null, null, null, null, null, null, null, null)
        for (t in s.db.allTables()) {
            for (c in t.constraints.filter { !it.isIndex }) out += arrayOf<Any?>(s.db.oidOf(c), c.name, namespaceOid(t.schema), if (c.primary) "p" else "u", false, false, true, relOid(s, t), 0L, idxOid(s, c), 0L, 0L, " ", " ", " ", true, 0, true,
                c.columns.map { t.attnum(it).toShort() }, null, null, null, null, null, null, null)
            for (ex in t.exclusions) out += arrayOf<Any?>(s.db.oidOf(ex), ex.name, namespaceOid(t.schema), "x", ex.deferrable, ex.initiallyDeferred, true, relOid(s, t), 0L, s.db.oidOf(Pair(ex, "index")), 0L, 0L, " ", " ", " ", true, 0, true,
                ex.elements.mapNotNull { e -> (e.expr as? com.sunbeamforce.lethe.sql.Expr.ColumnRef)?.let { c -> t.attnum(t.columnIndex(c.name)).toShort() } }, null, null, null, null, null, null, null)
            for (fk in t.foreignKeys) out += arrayOf<Any?>(s.db.oidOf(fk), fk.name, namespaceOid(t.schema), "f", false, false, true, relOid(s, t), 0L, fk.refTable.constraints.firstOrNull { it.columns == fk.refColumns }?.let { idxOid(s, it) } ?: 0L, 0L,
                relOid(s, fk.refTable), action(fk.onUpdate), action(fk.onDelete), "s", true, 0, true, fk.columns.map { t.attnum(it).toShort() }, fk.refColumns.map { fk.refTable.attnum(it).toShort() }, null, null, null, null, null, null)
            for (d in t.triggers.filter { it.constraint }) out += arrayOf<Any?>(s.db.oidOf(d.constraintKey), d.name, namespaceOid(t.schema), "t", d.deferrable, d.initiallyDeferred, true, relOid(s, t), 0L, 0L, 0L, 0L, " ", " ", " ", true, 0, true, null, null, null, null, null, null, null, null)
            for (ck in t.checks) out += arrayOf<Any?>(s.db.oidOf(ck), ck.name, namespaceOid(t.schema), "c", false, false, true, relOid(s, t), 0L, 0L, 0L, 0L, " ", " ", " ", ck.local, ck.inhCount, true, null, null, null, null, null, null, null, Deparse.expr(ck.expr))
            if (s.engine.version.major >= 18) for ((column, cname) in t.notNullNames) {          // every NOT NULL is a constraint row from 18 on
                val i = t.columnIndex(column); if (i < 0) continue
                val parentsWith = parentsWithNotNull(t, column)
                val inherited = parentsWith > 0 && column !in t.columnLocalNotNull
                out += arrayOf<Any?>(s.db.oidOf(Pair(t, "not null $column")), cname, namespaceOid(t.schema), "n", false, false, true, relOid(s, t), 0L, 0L, 0L, 0L, " ", " ", " ", !inherited, parentsWith, false,
                    listOf(t.attnum(i).toShort()), null, null, null, null, null, null, null)
            }
        }
        out
    }


    /** User triggers (the server also lists the internal triggers behind foreign keys; Lethe has none). */
    private val pgTrigger = VirtualRelation("pg_catalog", "pg_trigger", listOf(col("oid", oid), col("tgrelid", oid), col("tgparentid", oid), col("tgname", Name), col("tgfoid", oid), col("tgtype", Int2), col("tgenabled"), col("tgisinternal", Bool),
        col("tgconstrrelid", oid), col("tgconstrindid", oid), col("tgconstraint", oid), col("tgdeferrable", Bool), col("tginitdeferred", Bool), col("tgnargs", Int2), col("tgattr", int2vector), col("tgargs", Bytea), col("tgqual"), col("tgoldtable", Name), col("tgnewtable", Name))) { s ->
        val out = ArrayList<Array<Any?>>()
        fun add(owner: Relation, d: TriggerDef) {
            val type = (if (d.forEachRow) 1 else 0) or (when (d.timing) { "BEFORE" -> 2; "INSTEAD" -> 64; else -> 0 }) or (if ("INSERT" in d.events) 4 else 0) or (if ("DELETE" in d.events) 8 else 0) or (if ("UPDATE" in d.events) 16 else 0)
            out += arrayOf<Any?>(s.db.oidOf(d), s.db.oidOf(owner), 0L, d.name, s.db.oidOf(d.function), type.toShort(), if (d.enabled) "O" else "D", false, d.fromTable?.let { f -> relOid(s, f) } ?: 0L, 0L,
                if (d.constraint) s.db.oidOf(d.constraintKey) else 0L, d.deferrable, d.initiallyDeferred, d.args.size.toShort(), VectorType.of((d.updateColumns ?: emptySet()).map { ((owner as? Table)?.attnum(it) ?: (it + 1)).toShort() }), null, null, null, null)
        }
        for (t in s.db.allTables()) t.triggers.forEach { add(t, it) }
        for (v in s.db.allViews()) v.triggers.forEach { add(v, it) }
        out
    }

    private fun roleOid(s: EngineSession, name: String): Long = s.db.roleOid(name)
    private fun ownerName(o: String) = o.ifEmpty { "postgres" }
    private fun ownerOid(s: EngineSession, o: String): Long = s.db.roleOid(ownerName(o))
    private fun cmdChar(c: String) = when (c) { "SELECT" -> "r"; "INSERT" -> "a"; "UPDATE" -> "w"; "DELETE" -> "d"; else -> "*" }

    private val pgPolicy = VirtualRelation("pg_catalog", "pg_policy", listOf(col("oid", oid), col("polname", Name), col("polrelid", oid), col("polcmd"), col("polpermissive", Bool), col("polroles", oidVec), col("polqual"), col("polwithcheck"))) { s ->
        s.db.allTables().flatMap { t -> t.policies.map { p -> arrayOf<Any?>(s.db.oidOf(p), p.name, relOid(s, t), cmdChar(p.command), p.permissive, p.roles.map { roleOid(s, it) }, p.usingText, p.checkText) } }
    }

    private val pgPolicies = VirtualRelation("pg_catalog", "pg_policies", listOf(col("schemaname", Name), col("tablename", Name), col("policyname", Name), col("permissive"), col("roles", ArrayType(Name)), col("cmd"), col("qual"), col("with_check"))) { s ->
        s.db.allTables().flatMap { t -> t.policies.map { p -> arrayOf<Any?>(t.schema, t.name, p.name, if (p.permissive) "PERMISSIVE" else "RESTRICTIVE", p.roles, p.command, p.usingText, p.checkText) } }
    }

    private val empty = { name: String, cols: List<Column> -> VirtualRelation("pg_catalog", name, cols) { _ -> emptyList() } }
    /** The descriptions: the built-in ones (registry) and the `COMMENT ON` comments of tables, columns, and the objects that are kept by oid (statistics, collations, operators, casts, text search configurations). */
    private val descriptions = RegistryBackedRelation("pg_description") { s, _ -> userDescriptions(s) }

    private fun extensionDescriptions(s: EngineSession): List<Map<String, Any?>> =
        s.db.extensionBases.entries.flatMap { (ext, base) -> ExtensionRows.rows(ext, "pg_description", PostgresVersion.default.major, base) }

    private val builtinDescriptions = java.util.concurrent.ConcurrentHashMap<Pair<Int, Boolean>, Map<Triple<Long, Long, Int>, String>>()

    /** The comment on an object (`obj_description`, `col_description`, `shobj_description`): the session's own comments, then PostgreSQL's built-in ones. */
    fun descriptionOf(s: EngineSession, objoid: Long?, catalog: String?, sub: Int, shared: Boolean): String? {
        if (objoid == null) return null
        val classoid = catalog?.let { catalogRelationOid(it.removePrefix("pg_catalog.")) }
        if (!shared) (userDescriptions(s) + extensionDescriptions(s)).firstOrNull { it["objoid"] == objoid && (classoid == null || it["classoid"] == classoid) && it["objsubid"] == sub }?.let { return it["description"] as String }
        val major = PostgresVersion.default.major
        val index = builtinDescriptions.getOrPut(major to shared) {
            val rel = if (shared) "pg_shdescription" else "pg_description"
            RegistryTypes.rows(rel, major).associate { r -> if (shared) Triple(r[0] as Long, r[1] as Long, 0) to r[2] as String else Triple(r[0] as Long, r[1] as Long, (r[2] as Number).toInt()) to r[3] as String }
        }
        if (classoid != null) return index[Triple(objoid, classoid, sub)]
        return index.entries.firstOrNull { it.key.first == objoid && it.key.third == sub }?.value
    }

    /** The comments the session's database holds, as `pg_description` rows (the built-in ones come from the registry). */
    internal fun userDescriptions(s: EngineSession): List<Map<String, Any?>> {
        val classOf = mapOf("OBJECT_STATISTIC_EXT" to 3381L, "OBJECT_COLLATION" to 3456L, "OBJECT_OPERATOR" to 2617L, "OBJECT_CAST" to 2605L, "OBJECT_TSCONFIGURATION" to 3602L)
        val out = ArrayList<Map<String, Any?>>()
        for ((key, text) in s.db.comments) {
            val kind = key.substringBefore(':'); val rest = key.substringAfter(':')
            fun row(objoid: Long, classoid: Long, sub: Int) = mapOf("objoid" to objoid, "classoid" to classoid, "objsubid" to sub, "description" to text)
            when (kind) {
                "OBJECT_TABLE" -> s.db.allTables().firstOrNull { rest == it.name || rest == it.schema + "." + it.name }?.let { out += row(s.db.oidOf(it), 1259L, 0) }
                "OBJECT_COLUMN" -> { val col = rest.substringAfterLast('.'); val tn = rest.substringBeforeLast('.')
                    s.db.allTables().firstOrNull { tn == it.name || tn == it.schema + "." + it.name }?.let { t -> val i = t.columnIndex(col); if (i >= 0) out += row(s.db.oidOf(t), 1259L, t.attnum(i)) } }
                "OBJECT_FUNCTION", "OBJECT_PROCEDURE", "OBJECT_AGGREGATE", "OBJECT_ROUTINE" ->
                    s.db.allFunctions().firstOrNull { rest == it.name || rest == it.schema + "." + it.name }?.let { out += row(s.db.oidOf(it), 1255L, 0) }
                "OBJECT_VIEW", "OBJECT_MATVIEW" -> s.db.allViews().firstOrNull { rest == it.name || rest == it.schema + "." + it.name }?.let { out += row(s.db.oidOf(it), 1259L, 0) }
                    ?: s.db.allTables().firstOrNull { rest == it.name || rest == it.schema + "." + it.name }?.let { out += row(s.db.oidOf(it), 1259L, 0) }
                "OBJECT_SEQUENCE" -> s.db.allSequences().firstOrNull { (sch, q) -> rest == q.name || rest == sch + "." + q.name }?.let { out += row(s.db.oidOf(it.second), 1259L, 0) }
                "OBJECT_INDEX" -> indexes(s).firstOrNull { rest == it.name || rest == it.table.schema + "." + it.name }?.let { out += row(indexOid(s, it), 1259L, 0) }
                "OBJECT_SCHEMA" -> if (rest in s.db.schemaNames()) out += row(namespaceOid(rest), 2615L, 0)
                "OBJECT_PUBLICATION" -> s.db.publications.named(rest)?.let { out += row(s.db.oidOf(it), catalogRelationOid("pg_publication"), 0) }
                "OBJECT_FDW" -> s.db.foreign.wrapper(rest)?.let { out += row(s.db.oidOf(it), catalogRelationOid("pg_foreign_data_wrapper"), 0) }
                "OBJECT_FOREIGN_SERVER" -> s.db.foreign.server(rest)?.let { out += row(s.db.oidOf(it), catalogRelationOid("pg_foreign_server"), 0) }
                "OBJECT_TYPE", "OBJECT_DOMAIN" -> try { (s.regObject("regtype", rest) as? PgReg)?.let { out += row(it.oid, 1247L, 0) } } catch (e: PgException) { }
                else -> classOf[kind]?.let { c -> rest.toLongOrNull()?.let { out += row(it, c, 0) } }
            }
        }
        return out
    }
    private val depends = RegistryBackedRelation("pg_depend")
    private val pgParameterAcl = VirtualRelation("pg_catalog", "pg_parameter_acl", listOf(col("oid", oid), col("parname"), col("paracl", aclArr))) { s ->
        s.db.parameterAcls.entries.sortedBy { it.key }.map { (k, v) -> arrayOf<Any?>(s.db.oidOf(v), k, aclText(v)) }
    }
    private val pgDefaultAcl = VirtualRelation("pg_catalog", "pg_default_acl", listOf(col("oid", oid), col("defaclrole", oid), col("defaclnamespace", oid), col("defaclobjtype"), col("defaclacl", aclArr))) { s ->
        s.db.defaultAcls.map { d -> arrayOf<Any?>(s.db.oidOf(d), s.db.roleOid(d.role), d.schema?.let { namespaceOid(it) } ?: 0L, d.kind.toString(), aclText(d.acl)) }
    }
    private val pgAuthMembers = VirtualRelation("pg_catalog", "pg_auth_members", listOf(col("oid", oid), col("roleid", oid), col("member", oid), col("grantor", oid), col("admin_option", Bool), col("inherit_option", Bool), col("set_option", Bool))) { s ->
        s.db.memberships.map { m -> arrayOf<Any?>(s.db.oidOf(m), s.db.roleOid(m.role), s.db.roleOid(m.member), s.db.roleOid(m.grantor), m.admin, m.inherit, m.set) }
    }
    /** The functions: PostgreSQL's built-in ones from the registry and the ones users made (functions, procedures and aggregates). */
    private val procs = RegistryBackedRelation("pg_proc") { s, _ ->
        val major = PostgresVersion.default.major
        val lang = Registry.rows("pg_language", major).let { r -> r.rows.associate { it[r.column("lanname")]!! to it[r.column("oid")]!!.toLong() } }
        val user = s.db.allFunctions().sortedWith(compareBy({ it.schema }, { it.name }, { it.signature })).map { f ->
            val ins = f.inputParams
            val setReturning = f.returnKind == ReturnKind.SET_SCALAR || f.returnKind == ReturnKind.SET_ROWS
            val hasOut = f.params.any { it.mode != "IN" }          // OUT, INOUT, TABLE and VARIADIC parameters make the server write the modes
            val modeChars = f.params.map { when (it.mode) { "OUT" -> "o"; "INOUT" -> "b"; "VARIADIC" -> "v"; "TABLE" -> "t"; else -> "i" } }
            val retOid = when (f.returnKind) { ReturnKind.VOID -> 2278L; ReturnKind.TRIGGER -> 2279L; ReturnKind.SET_ROWS -> 2249L; else -> f.returnType?.let { typeOidOf(it) } ?: 2278L }
            mapOf("oid" to s.db.oidOf(f), "proname" to f.name, "pronamespace" to namespaceOid(f.schema), "proowner" to ownerOid(s, f.owner), "prolang" to (lang[f.language] ?: if (f.language == "sql") 14L else lang["plpgsql"] ?: 0L),
                "procost" to 100f, "prorows" to (if (setReturning) 1000f else 0f), "provariadic" to (ins.firstOrNull { it.mode == "VARIADIC" }?.let { (it.type as? ArrayType)?.element?.let { e -> typeOidOf(e) } } ?: 0L),
                "prosupport" to PgReg(0L, "-"), "prokind" to (if (f.procedure) "p" else "f"), "prosecdef" to f.securityDefiner, "proleakproof" to false, "proisstrict" to f.strict, "proretset" to setReturning,
                "provolatile" to (when (f.volatility) { "immutable" -> "i"; "stable" -> "s"; else -> "v" }), "proparallel" to "u", "pronargs" to ins.size.toShort(), "pronargdefaults" to ins.count { it.default != null }.toShort(),
                "prorettype" to retOid, "proargtypes" to VectorType.of(ins.map { typeOidOf(it.type) }), "proallargtypes" to (if (hasOut) f.params.map { typeOidOf(it.type) } else null),
                "proargmodes" to (if (hasOut) modeChars else null), "proargnames" to (if (f.params.any { it.name != null }) f.params.map { it.name ?: "" } else null), "prosrc" to f.body,
                "proacl" to aclText(f.acl), "proconfig" to f.config.map { "${it.first}=${it.second}" }.takeIf { it.isNotEmpty() })
        }
        val aggregates = s.db.allAggregates().map { a -> aggregateProc(s, a) }
        val constructors = s.db.allCustomRanges().flatMap { r -> rangeConstructors(s, r) }
        user + aggregates + constructors
    }
    /** The functions CREATE TYPE ... AS RANGE makes: the range constructors with two and three arguments and the three multirange constructors. */
    private fun rangeConstructors(s: EngineSession, r: RangeType): List<Map<String, Any?>> {
        val ns = namespaceOid(r.schema); val sub = typeOidOf(r.subtype); val m = r.multirange
        fun base(oid: Long, name: String, nargs: Int, ret: Long, strict: Boolean, src: String, args: List<Long>) = mapOf("oid" to oid, "proname" to name, "pronamespace" to ns, "proowner" to 10L, "prolang" to 12L, "procost" to 1f, "prorows" to 0f,
            "provariadic" to 0L, "prosupport" to PgReg(0L, "-"), "prokind" to "f", "prosecdef" to false, "proleakproof" to false, "proisstrict" to strict, "proretset" to false, "provolatile" to "i", "proparallel" to "s",
            "pronargs" to nargs.toShort(), "pronargdefaults" to 0.toShort(), "prorettype" to ret, "proargtypes" to VectorType.of(args), "prosrc" to src)
        return listOf(
            base(s.db.oidOf(Pair(r, "ctor2")), r.name, 2, r.oid.toLong(), false, "range_constructor2", listOf(sub, sub)),
            base(s.db.oidOf(Pair(r, "ctor3")), r.name, 3, r.oid.toLong(), false, "range_constructor3", listOf(sub, sub, 25L)),
            base(s.db.oidOf(Pair(m, "ctor0")), m.name, 0, m.oid.toLong(), true, "multirange_constructor0", emptyList()),
            base(s.db.oidOf(Pair(m, "ctor1")), m.name, 1, m.oid.toLong(), true, "multirange_constructor1", listOf(r.oid.toLong())),
            base(s.db.oidOf(Pair(m, "ctor2")), m.name, 1, m.oid.toLong(), true, "multirange_constructor2", listOf(r.arrayOid.toLong())) + mapOf("provariadic" to r.oid.toLong(), "proallargtypes" to listOf(r.arrayOid.toLong()), "proargmodes" to listOf("v")))
    }

    private fun aggregateProc(s: EngineSession, a: UserAggregate): Map<String, Any?> = mapOf("oid" to s.db.oidOf(a), "proname" to a.name, "pronamespace" to namespaceOid(a.schema), "proowner" to 10L, "prolang" to 12L, "procost" to 1f,
        "prorows" to 0f, "provariadic" to 0L, "prosupport" to PgReg(0L, "-"), "prokind" to "a", "prosecdef" to false, "proleakproof" to false, "proisstrict" to false, "proretset" to false, "provolatile" to "i", "proparallel" to "u",
        "pronargs" to a.argTypes.size.toShort(), "pronargdefaults" to 0.toShort(), "prorettype" to typeOidOf(a.stateType), "proargtypes" to VectorType.of(a.argTypes.map { typeOidOf(it) }), "prosrc" to "aggregate_dummy")
    /** A built-in function as a `regproc` by its name (the first of that name), or an entry with oid 0 for one that is not in the registry (an extension's). */
    private fun builtinProc(name: String): PgReg {
        val major = PostgresVersion.default.major
        val f = RegistryTypes.functionsNamed(major, name).firstOrNull() ?: return PgReg(0L, name)
        return PgReg(f.oid, if (RegistryTypes.functionsNamed(major, name).size > 1) "pg_catalog.$name" else name)
    }

    /** The function a CREATE AGGREGATE option names, as a `regproc`: a user function, else a built-in one of that name (the first, when overloaded). */
    private fun procRef(s: EngineSession, name: String?): PgReg {
        if (name == null) return PgReg(0L, "-")
        s.db.allFunctions().firstOrNull { it.name == name }?.let { return PgReg(s.db.oidOf(it), name) }
        val p = Registry.rows("pg_proc", PostgresVersion.default.major)
        val row = p.rows.firstOrNull { it[p.column("proname")] == name } ?: return PgReg(0L, "-")
        return PgReg(row[p.column("oid")]!!.toLong(), name)
    }

    /** The aggregates: built-in ones from the registry and the ones CREATE AGGREGATE made. */
    private val pgAggregate = RegistryBackedRelation("pg_aggregate") { s, _ ->
        s.db.allAggregates().map { a ->
            mapOf("aggfnoid" to PgReg(s.db.oidOf(a), a.name), "aggkind" to "n", "aggnumdirectargs" to 0.toShort(), "aggtransfn" to procRef(s, a.sfunc), "aggfinalfn" to procRef(s, a.finalfunc), "aggcombinefn" to PgReg(0L, "-"),
                "aggserialfn" to PgReg(0L, "-"), "aggdeserialfn" to PgReg(0L, "-"), "aggmtransfn" to PgReg(0L, "-"), "aggminvtransfn" to PgReg(0L, "-"), "aggmfinalfn" to PgReg(0L, "-"), "aggfinalextra" to false,
                "aggmfinalextra" to false, "aggfinalmodify" to "r", "aggmfinalmodify" to "r", "aggsortop" to 0L, "aggtranstype" to typeOidOf(a.stateType), "aggtransspace" to 0, "aggmtranstype" to 0L, "aggmtransspace" to 0,
                "agginitval" to a.initcond, "aggminitval" to null)
        }
    }
    private val am = RegistryBackedRelation("pg_am")
    private val pgLanguage = RegistryBackedRelation("pg_language")
    private val databases = legacyBacked("pg_database", listOf("oid", "datname", "datdba", "encoding", "datcollate", "datctype", "datistemplate", "datallowconn", "datconnlimit", "datacl", "dattablespace", "datlocprovider", "datfrozenxid", "datminmxid")) { s ->
        listOf(arrayOf<Any?>(5L, s.databaseName, 10L, 6, dbCollate, dbCollate, false, true, -1, aclText(s.db.databaseAcls[s.databaseName]), 1663L, "c", 0L, 1L), arrayOf<Any?>(1L, "template1", 10L, 6, dbCollate, dbCollate, true, true, -1, (aclText(s.db.databaseAcls["template1"]) ?: listOf("=c/postgres", "postgres=CTc/postgres")), 1663L, "c", 0L, 1L),
            arrayOf<Any?>(4L, "template0", 10L, 6, dbCollate, dbCollate, true, false, -1, (aclText(s.db.databaseAcls["template0"]) ?: listOf("=c/postgres", "postgres=CTc/postgres")), 1663L, "c", 0L, 1L), arrayOf<Any?>(6L, "postgres", 10L, 6, dbCollate, dbCollate, false, true, -1, aclText(s.db.databaseAcls["postgres"]), 1663L, "c", 0L, 1L))
    }

    // ---- settings, namespaces, roles ----------------------------------------------------------------------------------------------------

    private val settings = VirtualRelation("pg_catalog", "pg_settings",
        listOf("name", "setting", "unit", "category", "short_desc", "extra_desc", "context", "vartype", "source", "min_val", "max_val", "enumvals", "boot_val", "reset_val", "sourcefile").map { col(it) } + listOf(col("sourceline", Int4), col("pending_restart", Bool))) { s ->
        val current = s.settingsSnapshot()
        val rows = ArrayList<Array<Any?>>()
        for (d in Settings.all.values.sortedBy { it.name }) {
            if (!s.enforce.mayExamine(d.name)) continue
            val v = current[d.key] ?: Settings.bootValue(d)
            val boot = s.defaultOf(d.key) ?: Settings.bootValue(d)
            val listValued = d.name == "log_min_messages" && s.engine.version.major >= 19          // 19 turned it into a list of levels per process type: a string, with no enumeration
            rows += arrayOf<Any?>(d.name, Settings.baseValue(d, v), d.unit.ifEmpty { null }, "Lethe", "", null, d.context, if (listValued) "string" else d.vartype, if (v == boot) "default" else "session", d.min.ifEmpty { null }, d.max.ifEmpty { null },
                d.enumvals.takeIf { it.isNotEmpty() && !listValued }?.joinToString(",", "{", "}"), Settings.baseValue(d, boot), Settings.baseValue(d, boot), null, null, false)
        }
        for ((k, v) in current) if (Settings.find(k) == null) rows += arrayOf<Any?>(k, v, null, "Lethe", "", null, "user", "string", "session", null, null, null, v, v, null, null, false)
        rows
    }

    private val namespaces = VirtualRelation("pg_catalog", "pg_namespace", listOf(col("oid", oid), col("nspname"), col("nspowner", oid), col("nspacl", aclArr))) { s ->
        s.schemaNames().map { arrayOf<Any?>(namespaceOid(it), it, ownerOid(s, s.db.schemaOwner(it)), aclText(s.db.schemaAcls[it])) }
    }

    /** Every role as `pg_authid` lists it: the bootstrap superuser first (oid 10), then the created roles by name. */
    private fun roleRows(s: EngineSession): List<Pair<String, RoleAttrs>> =
        listOf((s.userName.takeIf { !s.db.roles.contains(it) } ?: "postgres") to RoleAttrs(superuser = true, createDb = true, createRole = true, login = true, replication = true, bypassRls = true)) + s.db.roles.sorted().map { it to (s.db.roleAttrs[it] ?: RoleAttrs()) }
    private fun roleConfig(s: EngineSession, name: String): Any? = s.db.settingDefaults[Pair(name, "")]?.map { (n, x) -> "$n=$x" }?.takeIf { it.isNotEmpty() }
    private val textArray = ArrayType(Text)
    private val roles = VirtualRelation("pg_catalog", "pg_roles", listOf(col("rolname"), col("rolsuper", Bool), col("rolinherit", Bool), col("rolcreaterole", Bool), col("rolcreatedb", Bool), col("rolcanlogin", Bool),
        col("rolreplication", Bool), col("rolconnlimit", Int4), col("rolpassword"), col("rolvaliduntil", Timestamptz), col("rolbypassrls", Bool), col("rolconfig", textArray), col("oid", oid))) { s ->
        roleRows(s).map { (r, a) -> arrayOf<Any?>(r, a.superuser, a.inherit, a.createRole, a.createDb, a.login, a.replication, a.connectionLimit, "********", a.validUntil, a.bypassRls, roleConfig(s, r), s.db.roleOid(r)) }
    }
    private val pgAuthid = VirtualRelation("pg_catalog", "pg_authid", listOf(col("oid", oid), col("rolname", Name), col("rolsuper", Bool), col("rolinherit", Bool), col("rolcreaterole", Bool), col("rolcreatedb", Bool), col("rolcanlogin", Bool),
        col("rolreplication", Bool), col("rolbypassrls", Bool), col("rolconnlimit", Int4), col("rolpassword"), col("rolvaliduntil", Timestamptz))) { s ->
        roleRows(s).map { (r, a) -> arrayOf<Any?>(s.db.roleOid(r), r, a.superuser, a.inherit, a.createRole, a.createDb, a.login, a.replication, a.bypassRls, a.connectionLimit, a.password, a.validUntil) }
    }
    private fun userRows(s: EngineSession, secret: Boolean) = roleRows(s).filter { it.second.login }.map { (r, a) ->
        arrayOf<Any?>(r, s.db.roleOid(r), a.createDb, a.superuser, a.replication, a.bypassRls, if (secret) a.password else "********", a.validUntil, roleConfig(s, r)) }
    private val userCols = listOf(col("usename", Name), col("usesysid", oid), col("usecreatedb", Bool), col("usesuper", Bool), col("userepl", Bool), col("usebypassrls", Bool), col("passwd"), col("valuntil", Timestamptz), col("useconfig", textArray))
    private val pgUser = VirtualRelation("pg_catalog", "pg_user", userCols) { s -> userRows(s, false) }
    private val pgShadow = VirtualRelation("pg_catalog", "pg_shadow", userCols) { s -> userRows(s, true) }
    private val pgGroup = VirtualRelation("pg_catalog", "pg_group", listOf(col("groname", Name), col("grosysid", oid), col("grolist", ArrayType(Oid)))) { s ->
        roleRows(s).filter { !it.second.login }.map { (r, _) -> arrayOf<Any?>(r, s.db.roleOid(r), s.db.memberships.filter { it.role == r }.map { s.db.roleOid(it.member) }.takeIf { it.isNotEmpty() }) }
    }

    // ---- information_schema -----------------------------------------------------------------------------------------------------------

    /** Does the current role own [h] (or is a member of its owner), or hold one of [letters] on it or on one of its columns? What `information_schema` decides before it shows an object. */
    private fun canSee(s: EngineSession, h: AclHolder, kind: Char, letters: String): Boolean {
        val cur = s.currentUserName()
        if (s.db.isSuper(cur) || h.owner.ifEmpty { "postgres" } in s.db.inheritedRoles(cur)) return true
        if (letters.any { s.grants.holds(cur, kind, h.owner.ifEmpty { "postgres" }, h.acl, it) }) return true
        val who = s.db.inheritedRoles(cur)
        val cols = (h as? Table)?.columnAcls ?: (h as? View)?.columnAcls
        return cols != null && cols.values.any { acl -> letters.any { Acls.allows(acl, who, it) } }
    }

    private fun canSeeColumn(s: EngineSession, h: AclHolder, column: String): Boolean {
        val cur = s.currentUserName()
        if (s.db.isSuper(cur) || h.owner.ifEmpty { "postgres" } in s.db.inheritedRoles(cur)) return true
        if ("arwx".any { s.grants.holds(cur, 'r', h.owner.ifEmpty { "postgres" }, h.acl, it) }) return true
        val acl = ((h as? Table)?.columnAcls ?: (h as? View)?.columnAcls)?.get(column) ?: return false
        val who = s.db.inheritedRoles(cur)
        return "arwx".any { Acls.allows(acl, who, it) }
    }
    /** Is the current role the named one or a member of it that inherits ("" is PUBLIC)? Superusers hold every role. */
    private fun usage(s: EngineSession, role: String): Boolean = s.db.isSuper(s.currentUserName()) || role in s.db.inheritedRoles(s.currentUserName())
    /** `YES` when the grantee may pass the privilege on: it holds the grant option, or it is (a member of) the owner or a superuser. */
    private fun grantable(s: EngineSession, e: AclEntry, l: Char, owner: String) = l in e.grantable || (e.grantee.isNotEmpty() && (s.db.isSuper(e.grantee) || owner in s.db.inheritedRoles(e.grantee)))
    private fun grantName(r: String) = if (r.isEmpty()) "PUBLIC" else r
    private val privilegeNames = mapOf('a' to "INSERT", 'r' to "SELECT", 'w' to "UPDATE", 'd' to "DELETE", 'D' to "TRUNCATE", 'x' to "REFERENCES", 't' to "TRIGGER", 'm' to "MAINTAIN", 'U' to "USAGE", 'X' to "EXECUTE", 'C' to "CREATE")

    private fun info(name: String, cols: List<Column>, rows: (EngineSession) -> List<Array<Any?>>) = VirtualRelation("information_schema", name, cols, source = rows)

    private val infoTables = info("tables", listOf("table_catalog", "table_schema", "table_name", "table_type", "self_referencing_column_name", "reference_generation", "user_defined_type_catalog", "user_defined_type_schema", "user_defined_type_name",
        "is_insertable_into", "is_typed", "commit_action").map { col(it) }) { s ->
        s.db.allTables().filter { it.matviewQuery == null && !s.isOtherTemp(it.schema) && canSee(s, it, 'r', Acls.relationAll) }.map { t -> arrayOf<Any?>(s.databaseName, t.schema, t.name, (if (t.foreignServer != null) "FOREIGN" else if (isTempSchema(t.schema)) "LOCAL TEMPORARY" else "BASE TABLE"), null, null, null, null, null, "YES", "NO", null) } +
            s.db.allViews().filter { !s.isOtherTemp(it.schema) && canSee(s, it, 'r', Acls.relationAll) }.map { v -> val ins = (try { UpdatableViews.resolve(s, v, "INSERT"); true } catch (e: PgException) { false }); arrayOf<Any?>(s.databaseName, v.schema, v.name, (if (isTempSchema(v.schema)) "LOCAL TEMPORARY" else "VIEW"), null, null, null, null, null, if (ins) "YES" else "NO", "NO", null) }
    }

    private val infoViews = info("views", listOf("table_catalog", "table_schema", "table_name", "view_definition", "check_option", "is_updatable", "is_insertable_into").map { col(it) }) { s ->
        s.db.allViews().filter { !s.isOtherTemp(it.schema) && canSee(s, it, 'r', Acls.relationAll) }.map { v -> val u = (try { UpdatableViews.resolve(s, v, "UPDATE"); true } catch (e: PgException) { false }); val ins = u
            arrayOf<Any?>(s.databaseName, v.schema, v.name, ViewDeparser.definitionOrNull(s, v), when (v.checkOption) { "LOCAL" -> "LOCAL"; "CASCADED" -> "CASCADED"; else -> "NONE" }, if (u) "YES" else "NO", if (ins) "YES" else "NO") }
    }

    private val pgViews = VirtualRelation("pg_catalog", "pg_views", listOf(col("schemaname", Name), col("viewname", Name), col("viewowner", Name), col("definition"))) { s ->
        s.db.allViews().map { v -> arrayOf<Any?>(v.schema, v.name, ownerName(v.owner), ViewDeparser.definitionOrNull(s, v)) }
    }

    private val pgCursors = VirtualRelation("pg_catalog", "pg_cursors", listOf(col("name"), col("statement"), col("is_holdable", Bool), col("is_binary", Bool), col("is_scrollable", Bool), col("creation_time", Timestamptz))) { s ->
        s.cursors.open.values.map { c -> arrayOf<Any?>(c.name, c.sql, c.hold, false, c.scroll, com.sunbeamforce.lethe.engine.types.PgTimestamp(s.engine.nowMicros())) }
    }

    private val regtypeArray = ArrayType(com.sunbeamforce.lethe.engine.types.RegObjType.RegType)
    /** The text search configurations: the two Lethe has and the ones CREATE TEXT SEARCH CONFIGURATION made. */
    private val pgTsConfig = RegistryBackedRelation("pg_ts_config") { s, _ ->
        s.db.allTsConfigs().map { c -> mapOf("oid" to s.db.oidOf(c), "cfgname" to c.name, "cfgnamespace" to namespaceOid(c.schema), "cfgowner" to ownerOid(s, c.owner), "cfgparser" to 3722L) }
    }

    /** The casts: PostgreSQL's built-in ones from the registry and the ones CREATE CAST made. */
    private val pgCast = RegistryBackedRelation("pg_cast") { s, _ ->
        s.db.allCasts().map { c -> mapOf("oid" to s.db.oidOf(c), "castsource" to typeOidOf(c.source), "casttarget" to typeOidOf(c.target), "castfunc" to (c.function?.let { s.db.oidOf(it) } ?: 0L), "castcontext" to c.context.toString(), "castmethod" to c.method.toString()) }
    }

    /** The operators: PostgreSQL's built-in ones from the registry and the ones CREATE OPERATOR made. */
    private val pgOperator = RegistryBackedRelation("pg_operator") { s, _ ->
        val all = s.db.allOperators()
        fun other(o: UserOperator, name: String?): Long = if (name == null) 0L else all.firstOrNull { it.name == name }?.let { s.db.oidOf(it) } ?: 0L
        all.map { o ->
            mapOf("oid" to s.db.oidOf(o), "oprname" to o.name, "oprnamespace" to namespaceOid(o.schema), "oprowner" to ownerOid(s, o.owner), "oprkind" to (if (o.left == null) "l" else "b"), "oprcanmerge" to o.merges, "oprcanhash" to o.hashes,
                "oprleft" to (o.left?.let { typeOidOf(it) } ?: 0L), "oprright" to (o.right?.let { typeOidOf(it) } ?: 0L), "oprresult" to (o.function.returnType?.let { typeOidOf(it) } ?: 0L), "oprcom" to other(o, o.commutator), "oprnegate" to other(o, o.negator),
                "oprcode" to PgReg(s.db.oidOf(o.function), o.function.name), "oprrest" to PgReg(0L, "-"), "oprjoin" to PgReg(0L, "-"))
        }
    }

    /** The collations: the few every database has (registry) and the ones CREATE COLLATION made (a real server also lists every locale of the operating system). */
    private val pgCollation = RegistryBackedRelation("pg_collation") { s, _ ->
        s.db.allCollations().map { c ->
            mapOf("oid" to s.db.oidOf(c), "collname" to c.name, "collnamespace" to namespaceOid(c.schema), "collowner" to ownerOid(s, c.owner), "collprovider" to c.provider.toString(), "collisdeterministic" to true, "collencoding" to c.encoding,
                "collcollate" to c.collate, "collctype" to c.ctype, "collversion" to c.version)
        }
    }

    /** Extended statistics objects. */
    private val pgStatisticExt = VirtualRelation("pg_catalog", "pg_statistic_ext", listOf(col("oid", oid), col("stxrelid", oid), col("stxname", Name), col("stxnamespace", oid), col("stxowner", oid), col("stxstattarget", Int4),
        col("stxkeys", int2vector), col("stxkind", ArrayType(Text)), col("stxexprs"))) { s ->
        s.db.allStatistics().map { o ->
            arrayOf<Any?>(s.db.oidOf(o), relOid(s, o.table), o.name, namespaceOid(o.schema), ownerOid(s, o.owner), o.target ?: if (s.engine.version.major >= 17) null else -1,
                VectorType.of(o.columns.map { c -> o.table.attnum(o.table.columnIndex(c)).toShort() }), o.kinds.map { it.toString() }, if (o.exprs.isEmpty()) null else o.exprs.joinToString(", ") { Deparse.expr(it) })
        }
    }
    /** What ANALYZE would collect for them: Lethe collects none, so the relation is always empty. */
    private val pgStatisticExtData = VirtualRelation("pg_catalog", "pg_statistic_ext_data", listOf(col("stxoid", oid), col("stxdinherit", Bool), col("stxdndistinct"), col("stxddependencies"), col("stxdmcv"), col("stxdexpr"))) { _ -> emptyList() }
    private val pgStatsExt = VirtualRelation("pg_catalog", "pg_stats_ext", listOf(col("schemaname", Name), col("tablename", Name), col("statistics_schemaname", Name), col("statistics_name", Name), col("statistics_owner", Name),
        col("attnames", ArrayType(Name)), col("exprs", ArrayType(Text)), col("kinds", ArrayType(Text)), col("inherited", Bool), col("n_distinct"), col("dependencies"), col("most_common_vals", ArrayType(Text)),
        col("most_common_val_nulls", ArrayType(Bool)), col("most_common_freqs", ArrayType(Float8)), col("most_common_base_freqs", ArrayType(Float8)))) { _ -> emptyList() }

    /** Prepared transactions are disabled (`max_prepared_transactions = 0`), so the view is always empty. */
    private val pgPreparedXacts = VirtualRelation("pg_catalog", "pg_prepared_xacts", listOf(col("transaction", Text), col("gid"), col("prepared", Timestamptz), col("owner", Name), col("database", Name))) { _ -> emptyList() }

    private val pgPreparedStatements = VirtualRelation("pg_catalog", "pg_prepared_statements", listOf(col("name"), col("statement"), col("prepare_time", Timestamptz), col("parameter_types", regtypeArray), col("result_types", regtypeArray),
        col("from_sql", Bool), col("generic_plans", Int8), col("custom_plans", Int8))) { s ->
        fun regs(types: List<PgType>?): List<Any?>? = types?.map { com.sunbeamforce.lethe.engine.types.PgReg(it.oid.toLong(), Functions.formatType(it.oid, -1)) }
        s.sqlPrepared.map { (name, p) ->
            arrayOf<Any?>(name, p.text, com.sunbeamforce.lethe.engine.types.PgTimestamp(p.at), regs(p.types) ?: ArrayList<Any?>(), regs(p.columns?.map { it.type }), true, 0L, 0L)
        }
    }

    private val pgPartitioned = VirtualRelation("pg_catalog", "pg_partitioned_table", listOf(col("partrelid", oid), col("partstrat"), col("partnatts", Int2), col("partdefid", oid), col("partattrs"), col("partclass"), col("partcollation"), col("partexprs"))) { s ->
        s.db.allTables().filter { it.partitionKey != null }.map { t ->
            val k = t.partitionKey!!
            arrayOf<Any?>(relOid(s, t), when (k.strategy) { "RANGE" -> "r"; "LIST" -> "l"; else -> "h" }, k.columns.size.toShort(), t.partitions.firstOrNull { it.bound === PartitionBound.Default }?.let { relOid(s, it.table) } ?: 0L, k.columns.joinToString(" ") { (it + 1).toString() }, "", "", null)
        }
    }

    private val pgInherits = VirtualRelation("pg_catalog", "pg_inherits", listOf(col("inhrelid", oid), col("inhparent", oid), col("inhseqno", Int4), col("inhdetachpending", Bool))) { s ->
        s.db.allTables().filter { it.partitionParent != null }.map { t -> arrayOf<Any?>(relOid(s, t), relOid(s, t.partitionParent!!), 1, false) } +
            s.db.allTables().flatMap { t -> t.inheritParents.mapIndexed { i, p -> arrayOf<Any?>(relOid(s, t), relOid(s, p), i + 1, false) } }
    }

    private val pgMatviews = VirtualRelation("pg_catalog", "pg_matviews", listOf(col("schemaname", Name), col("matviewname", Name), col("matviewowner", Name), col("tablespace", Name), col("hasindexes", Bool), col("ispopulated", Bool), col("definition"))) { s ->
        s.db.allTables().filter { it.matviewQuery != null }.map { t -> arrayOf<Any?>(t.schema, t.name, ownerName(t.owner), null, t.constraints.isNotEmpty() || t.plainIndexes.isNotEmpty(), t.populated, null) }
    }

    /** The installed extensions: plpgsql from the registry, the others from what `CREATE EXTENSION` placed (see [ExtensionRows]). */
    private val pgExtension = RegistryBackedRelation("pg_extension")

    private val dbRoleSetting = VirtualRelation("pg_catalog", "pg_db_role_setting", listOf(col("setdatabase", oid), col("setrole", oid), col("setconfig", ArrayType(Text)))) { s ->
        s.db.settingDefaults.entries.sortedBy { it.key.first + "/" + it.key.second }.map { (k, v) ->
            arrayOf<Any?>(if (k.second.isEmpty()) 0L else 5L, if (k.first.isEmpty()) 0L else s.db.roleOid(k.first), v.map { (n, x) -> "$n=$x" })
        }
    }

    private val pgSequences = VirtualRelation("pg_catalog", "pg_sequences", listOf(col("schemaname", Name), col("sequencename", Name), col("sequenceowner", Name), col("data_type", RegObjType.RegType), col("start_value", Int8), col("min_value", Int8),
        col("max_value", Int8), col("increment_by", Int8), col("cycle", Bool), col("cache_size", Int8), col("last_value", Int8))) { s ->
        s.db.allSequences().sortedWith(compareBy({ it.first }, { it.second.name })).map { (schema, q) ->
            val type = when (q.dataType) { "smallint" -> PgReg(21, "smallint"); "integer" -> PgReg(23, "integer"); else -> PgReg(20, "bigint") }
            arrayOf<Any?>(schema, q.name, ownerName(q.owner), type, q.start, q.min, q.max, q.increment, q.cycle, q.cache, q.reservedEnd)
        }
    }

    private val pgAvailableExtensions = VirtualRelation("pg_catalog", "pg_available_extensions", listOf(col("name", Name), col("default_version"), col("installed_version"), col("comment"))) { s ->
        Extras.available.entries.sortedBy { it.key }.map { (n, v) -> arrayOf<Any?>(n, v.first, s.db.extensions[n], v.second) }
    }

    private val pgAvailableExtensionVersions = VirtualRelation("pg_catalog", "pg_available_extension_versions", listOf(col("name", Name), col("version"), col("installed", Bool), col("superuser", Bool), col("trusted", Bool),
        col("relocatable", Bool), col("schema", Name), col("requires", ArrayType(Name)), col("comment"))) { s ->
        Extras.available.entries.sortedBy { it.key }.flatMap { (n, v) -> Extras.versionsOf(n, v.first).map { ver -> arrayOf<Any?>(n, ver, s.db.extensions[n] == ver, false, true, false, null, null, v.second) } }
    }

    private val pgTables = VirtualRelation("pg_catalog", "pg_tables", listOf(col("schemaname", Name), col("tablename", Name), col("tableowner", Name), col("tablespace", Name), col("hasindexes", Bool), col("hasrules", Bool), col("hastriggers", Bool), col("rowsecurity", Bool))) { s ->
        s.db.allTables().filter { it.matviewQuery == null && it.foreignServer == null }.map { t -> arrayOf<Any?>(t.schema, t.name, ownerName(t.owner), null, t.constraints.isNotEmpty() || t.plainIndexes.isNotEmpty(), false, t.foreignKeys.isNotEmpty(), t.rowSecurity) }
    }

    private fun dataTypeName(t: PgType) = when (t) { is com.sunbeamforce.lethe.engine.types.EnumType -> "USER-DEFINED"; Citext -> "USER-DEFINED"; is VarcharType -> "character varying"; is CharType -> "character"; is BitType -> "bit"; is VarbitType -> "bit varying"; is NumericType -> "numeric"; is ArrayType -> "ARRAY"; else -> TypeSupport.display(t) }

    private val infoColumns = info("columns", listOf("table_catalog", "table_schema", "table_name", "column_name").map { col(it) } + listOf(col("ordinal_position", Int4), col("column_default"), col("is_nullable"), col("data_type"),
        col("character_maximum_length", Int4), col("character_octet_length", Int4), col("numeric_precision", Int4), col("numeric_precision_radix", Int4), col("numeric_scale", Int4), col("datetime_precision", Int4), col("interval_type"),
        col("interval_precision", Int4), col("domain_catalog"), col("domain_schema"), col("domain_name"), col("udt_catalog"), col("udt_schema"), col("udt_name"), col("is_identity"), col("identity_generation"), col("identity_start"), col("identity_increment"), col("identity_maximum"),
        col("identity_minimum"), col("identity_cycle"), col("is_generated"), col("generation_expression"), col("is_updatable"))) { s ->
        (s.db.allTables().filter { it.matviewQuery == null && !s.isOtherTemp(it.schema) && canSee(s, it, 'r', "arwx") }.map { it as Relation } + s.db.allViews().filter { !s.isOtherTemp(it.schema) && canSee(s, it, 'r', "arwx") }).flatMap { t -> t.columns.mapIndexed { i, c -> i to c }.filter { (_, c) -> canSeeColumn(s, t as AclHolder, c.name) }.map { (i, c) ->
            val ty = c.type
            arrayOf<Any?>(s.databaseName, t.schema, t.name, c.name, (t as? Table)?.attnum(i) ?: (i + 1), c.default?.takeIf { c.identity == null && c.generated == null }?.let { Deparse.expr(it, ty) }, if (c.notNull) "NO" else "YES", dataTypeName(ty),
                (ty as? VarcharType)?.limit ?: (ty as? CharType)?.limit ?: (ty as? BitType)?.limit ?: (ty as? VarbitType)?.limit, null, when (ty) { Int2 -> 16; Int4 -> 32; Int8 -> 64; is NumericType -> ty.precision; Float4 -> 24; Float8 -> 53; else -> null },
                when (ty) { Int2, Int4, Int8, Float4, Float8 -> 2; is NumericType -> if (ty.precision != null) 10 else null; else -> null }, when (ty) { Int2, Int4, Int8 -> 0; is NumericType -> if (ty.precision != null) ty.scale ?: 0 else null; else -> null },
                if (ty === Date) 0 else if (ty === Time || ty === TimeTz || ty === Timestamp || ty === Timestamptz) 6 else null, null, null, c.domain?.let { s.databaseName }, c.domain?.schema, c.domain?.name, s.databaseName, "pg_catalog",
                when (ty) { is VarcharType -> "varchar"; is CharType -> "bpchar"; is BitType -> "bit"; is VarbitType -> "varbit"; TimeTz -> "timetz"; Int2 -> "int2"; Int4 -> "int4"; Int8 -> "int8"; else -> ty.name }, if (c.identity != null) "YES" else "NO",
                when (c.identity) { com.sunbeamforce.lethe.sql.Statement.IdentityKind.ALWAYS -> "ALWAYS"; com.sunbeamforce.lethe.sql.Statement.IdentityKind.BY_DEFAULT -> "BY DEFAULT"; null -> null }, if (c.identity != null) "1" else null, if (c.identity != null) "1" else null,
                if (c.identity != null) "9223372036854775807" else null, if (c.identity != null) "1" else null, if (c.identity != null) "NO" else null, if (c.generated != null) "ALWAYS" else "NEVER", c.generated?.let { Deparse.expr(it) }, "YES")
        } }
    }

    private val infoDomains = info("domains", listOf("domain_catalog", "domain_schema", "domain_name", "data_type").map { col(it) } + listOf(col("character_maximum_length", Int4), col("character_octet_length", Int4), col("numeric_precision", Int4),
        col("numeric_precision_radix", Int4), col("numeric_scale", Int4), col("datetime_precision", Int4)) + listOf("interval_type", "interval_precision", "domain_default", "udt_catalog", "udt_schema", "udt_name", "dtd_identifier").map { col(it) }) { s ->
        s.db.allDomains().sortedBy { it.name }.map { d ->
            val ty = d.base
            arrayOf<Any?>(s.databaseName, d.schema, d.name, dataTypeName(ty), (ty as? VarcharType)?.limit ?: (ty as? CharType)?.limit, null, when (ty) { Int2 -> 16; Int4 -> 32; Int8 -> 64; is NumericType -> ty.precision; Float4 -> 24; Float8 -> 53; else -> null },
                when (ty) { Int2, Int4, Int8, Float4, Float8 -> 2; is NumericType -> if (ty.precision != null) 10 else null; else -> null }, when (ty) { Int2, Int4, Int8 -> 0; is NumericType -> if (ty.precision != null) ty.scale ?: 0 else null; else -> null },
                if (ty === Date) 0 else if (ty === Time || ty === Timestamp || ty === Timestamptz) 6 else null, null, null, d.default?.let { Deparse.expr(it, ty) }, s.databaseName, "pg_catalog",
                when (ty) { is VarcharType -> "varchar"; is CharType -> "bpchar"; Int2 -> "int2"; Int4 -> "int4"; Int8 -> "int8"; else -> ty.name }, "1")
        }
    }

    private val infoDomainConstraints = info("domain_constraints", listOf("constraint_catalog", "constraint_schema", "constraint_name", "domain_catalog", "domain_schema", "domain_name", "is_deferrable", "initially_deferred").map { col(it) }) { s ->
        s.db.allDomains().flatMap { d -> d.checks.map { c -> arrayOf<Any?>(s.databaseName, d.schema, c.name, s.databaseName, d.schema, d.name, "NO", "NO") } }
    }

    private fun relationsWithAcl(s: EngineSession): List<Triple<String, String, AclHolder>> =
        s.db.allTables().filter { it.matviewQuery == null && !s.isOtherTemp(it.schema) }.map { Triple(it.schema, it.name, it as AclHolder) } + s.db.allViews().filter { !s.isOtherTemp(it.schema) }.map { Triple(it.schema, it.name, it as AclHolder) }

    private fun tablePrivilegeRows(s: EngineSession, grantGate: (AclEntry) -> Boolean): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        for ((schema, name, h) in relationsWithAcl(s)) {
            if (!canSee(s, h, 'r', Acls.relationAll)) continue
            val owner = h.owner.ifEmpty { "postgres" }
            for (e in h.acl ?: Acls.default('r', owner)) {
                if (!grantGate(e)) continue
                for (l in e.privs) if (l != 'm') out += arrayOf<Any?>(e.grantor, grantName(e.grantee), s.databaseName, schema, name, privilegeNames[l], if (grantable(s, e, l, owner)) "YES" else "NO", if (l == 'r') "YES" else "NO")
            }
        }
        return out
    }
    private val tablePrivCols = listOf("grantor", "grantee", "table_catalog", "table_schema", "table_name", "privilege_type", "is_grantable", "with_hierarchy").map { col(it) }
    private val infoTablePrivileges = info("table_privileges", tablePrivCols) { s -> tablePrivilegeRows(s) { e -> usage(s, e.grantor) || usage(s, e.grantee) || e.grantee.isEmpty() } }
    private val infoRoleTableGrants = info("role_table_grants", tablePrivCols) { s -> tablePrivilegeRows(s) { e -> usage(s, e.grantor) || usage(s, e.grantee) } }
    private fun columnPrivilegeRows(s: EngineSession, gate: (String, String) -> Boolean): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        for ((schema, name, h) in relationsWithAcl(s)) {
            if (!canSee(s, h, 'r', "arwx")) continue
            val owner = h.owner.ifEmpty { "postgres" }
            val columns = (h as? Table)?.columns ?: (h as View).columns
            val colAcls = (h as? Table)?.columnAcls ?: (h as View).columnAcls
            for (c in columns) {
                val rows = LinkedHashSet<List<Any?>>()
                for (e in (h.acl ?: Acls.default('r', owner)) + (colAcls[c.name] ?: emptyList())) for (l in e.privs) if (l in "arwx") rows += listOf(e.grantor, e.grantee, privilegeNames[l], if (grantable(s, e, l, owner)) "YES" else "NO")
                for (r in rows) if (gate(r[0] as String, r[1] as String)) out += arrayOf<Any?>(r[0], grantName(r[1] as String), s.databaseName, schema, name, c.name, r[2], r[3])
            }
        }
        return out
    }
    private val columnPrivCols = listOf("grantor", "grantee", "table_catalog", "table_schema", "table_name", "column_name", "privilege_type", "is_grantable").map { col(it) }
    private val infoColumnPrivileges = info("column_privileges", columnPrivCols) { s -> columnPrivilegeRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) || ge.isEmpty() } }
    private val infoRoleColumnGrants = info("role_column_grants", columnPrivCols) { s -> columnPrivilegeRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) } }
    private fun usageRows(s: EngineSession, gate: (String, String) -> Boolean): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        fun add(schema: String, name: String, type: String, h: AclHolder, kind: Char) {
            val owner = h.owner.ifEmpty { "postgres" }
            for (e in h.acl ?: Acls.default(kind, owner)) if (gate(e.grantor, e.grantee)) for (l in e.privs) if (l == 'U') out += arrayOf<Any?>(e.grantor, grantName(e.grantee), s.databaseName, schema, name, type, "USAGE", if (grantable(s, e, l, owner)) "YES" else "NO")
        }
        for ((schema, q) in s.db.allSequences()) if (!s.isOtherTemp(schema)) add(schema, q.name, "SEQUENCE", q, 'S')
        for (d in s.db.allDomains()) add(d.schema, d.name, "DOMAIN", d, 'T')
        return out
    }
    private val usageCols = listOf("grantor", "grantee", "object_catalog", "object_schema", "object_name", "object_type", "privilege_type", "is_grantable").map { col(it) }
    private val infoUsagePrivileges = info("usage_privileges", usageCols) { s -> usageRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) || ge.isEmpty() } }
    private val infoRoleUsageGrants = info("role_usage_grants", usageCols) { s -> usageRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) } }

    /** User functions and procedures the current role may see (it owns them or may execute them). */
    private fun visibleRoutines(s: EngineSession) = s.db.allFunctions().filter { f -> !f.polymorphic && (s.db.isSuper(s.currentUserName()) || f.owner.ifEmpty { "postgres" } in s.db.inheritedRoles(s.currentUserName()) || s.grants.holds(s.currentUserName(), 'f', f.owner.ifEmpty { "postgres" }, f.acl, 'X')) }.sortedWith(compareBy({ it.schema }, { it.name }, { it.signature }))
    private fun specificName(s: EngineSession, f: UserFunction) = f.name + "_" + s.db.oidOf(f)
    private val routineCols = listOf("specific_catalog", "specific_schema", "specific_name", "routine_catalog", "routine_schema", "routine_name", "routine_type", "module_catalog", "module_schema", "module_name", "udt_catalog", "udt_schema", "udt_name", "data_type",
        "character_maximum_length", "character_octet_length", "character_set_catalog", "character_set_schema", "character_set_name", "collation_catalog", "collation_schema", "collation_name", "numeric_precision", "numeric_precision_radix", "numeric_scale",
        "datetime_precision", "interval_type", "interval_precision", "type_udt_catalog", "type_udt_schema", "type_udt_name", "scope_catalog", "scope_schema", "scope_name", "maximum_cardinality", "dtd_identifier", "routine_body", "routine_definition",
        "external_name", "external_language", "parameter_style", "is_deterministic", "sql_data_access", "is_null_call", "sql_path", "schema_level_routine", "max_dynamic_result_sets", "is_user_defined_cast", "is_implicitly_invocable", "security_type",
        "to_sql_specific_catalog", "to_sql_specific_schema", "to_sql_specific_name", "as_locator", "created", "last_altered", "new_savepoint_level", "is_udt_dependent").map { col(it) }
    private val infoRoutines = info("routines", routineCols) { s ->
        visibleRoutines(s).map { f ->
            val ret = f.returnType
            val row = arrayOfNulls<Any?>(routineCols.size)
            fun put(n: String, v: Any?) { row[routineCols.indexOfFirst { it.name == n }] = v }
            put("specific_catalog", s.databaseName); put("specific_schema", f.schema); put("specific_name", specificName(s, f)); put("routine_catalog", s.databaseName); put("routine_schema", f.schema); put("routine_name", f.name)
            put("routine_type", if (f.procedure) "PROCEDURE" else "FUNCTION")
            if (!f.procedure && ret != null) { put("data_type", dataTypeName(ret)); put("type_udt_catalog", s.databaseName); put("type_udt_schema", "pg_catalog"); put("type_udt_name", TypeSupport.display(ret)) }
            put("routine_body", if (f.language == "sql" || f.language == "plpgsql") (if (f.language == "sql") "SQL" else "EXTERNAL") else "EXTERNAL"); put("routine_definition", f.body.ifEmpty { null })
            put("external_language", f.language.uppercase()); put("parameter_style", "GENERAL"); put("is_deterministic", if (f.volatility == "immutable") "YES" else "NO"); put("sql_data_access", "MODIFIES"); put("is_null_call", if (f.strict) "YES" else "NO")
            put("schema_level_routine", "YES"); put("max_dynamic_result_sets", 0); put("is_user_defined_cast", "NO"); put("is_implicitly_invocable", "NO"); put("security_type", if (f.securityDefiner) "DEFINER" else "INVOKER"); put("as_locator", "NO"); put("is_udt_dependent", "NO")
            row
        }
    }
    private fun routinePrivilegeRows(s: EngineSession, gate: (String, String) -> Boolean): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        for (f in visibleRoutines(s)) {
            val owner = f.owner.ifEmpty { "postgres" }
            for (e in f.acl ?: Acls.default('f', owner)) if (gate(e.grantor, e.grantee) && 'X' in e.privs) out += arrayOf<Any?>(e.grantor, grantName(e.grantee), s.databaseName, f.schema, specificName(s, f), s.databaseName, f.schema, f.name, "EXECUTE", if (grantable(s, e, 'X', owner)) "YES" else "NO")
        }
        return out
    }
    private val routinePrivCols = listOf("grantor", "grantee", "specific_catalog", "specific_schema", "specific_name", "routine_catalog", "routine_schema", "routine_name", "privilege_type", "is_grantable").map { col(it) }
    private val infoRoutinePrivileges = info("routine_privileges", routinePrivCols) { s -> routinePrivilegeRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) || ge.isEmpty() } }
    private val infoRoleRoutineGrants = info("role_routine_grants", routinePrivCols) { s -> routinePrivilegeRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) } }
    /** The composite types (and the row types of tables and views): `TYPE USAGE` goes to everybody by default. */
    private fun udtRows(s: EngineSession, gate: (String, String) -> Boolean): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        for ((schema, name, h) in relationsWithAcl(s)) {
            val owner = h.owner.ifEmpty { "postgres" }
            for (e in Acls.default('T', owner)) if (gate(e.grantor, e.grantee)) out += arrayOf<Any?>(e.grantor, grantName(e.grantee), s.databaseName, schema, name, "TYPE USAGE", if (e.grantee.isNotEmpty() && (e.grantee == owner || s.db.isSuper(e.grantee))) "YES" else "NO")
        }
        return out
    }
    private val udtCols = listOf("grantor", "grantee", "udt_catalog", "udt_schema", "udt_name", "privilege_type", "is_grantable").map { col(it) }
    private val infoUdtPrivileges = info("udt_privileges", udtCols) { s -> udtRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) || ge.isEmpty() } }
    private val infoRoleUdtGrants = info("role_udt_grants", udtCols) { s -> udtRows(s) { gr, ge -> usage(s, gr) || usage(s, ge) } }
    private val infoApplicableRoles = info("applicable_roles", listOf("grantee", "role_name", "is_grantable").map { col(it) }) { s ->
        s.db.memberships.filter { usage(s, it.member) }.map { arrayOf<Any?>(it.member, it.role, if (it.admin) "YES" else "NO") }.distinct().sortedWith(compareBy({ it[0] as String }, { it[1] as String }))
    }
    private val infoEnabledRoles = info("enabled_roles", listOf(col("role_name"))) { s ->
        (s.db.roles + "postgres").filter { usage(s, it) }.sorted().map { arrayOf<Any?>(it) }
    }

    private val infoSequences = info("sequences", listOf("sequence_catalog", "sequence_schema", "sequence_name", "data_type", "numeric_precision", "numeric_precision_radix", "numeric_scale", "start_value", "minimum_value", "maximum_value", "increment", "cycle_option").map { col(it) }) { s ->
        // sequences behind identity columns are not listed (Postgres hides them through an internal dependency)
        val hidden = s.db.allTables().flatMap { t -> t.columns.filter { it.identity != null }.mapNotNull { c -> (c.default as? com.sunbeamforce.lethe.sql.Expr.Call)?.args?.firstOrNull()?.let { (it as? com.sunbeamforce.lethe.sql.Expr.Const)?.text?.substringAfter('.') } } }.toSet()
        s.db.allSequences().filter { it.second.name !in hidden && !s.isOtherTemp(it.first) && canSee(s, it.second, 'S', "rwU") }.map { (schema, q) -> arrayOf<Any?>(s.databaseName, schema, q.name, "bigint", "64", "2", "0", q.start.toString(), q.min.toString(), q.max.toString(), q.increment.toString(), if (q.cycle) "YES" else "NO") }
    }

    private val infoSchemata = info("schemata", listOf("catalog_name", "schema_name", "schema_owner", "default_character_set_catalog", "default_character_set_schema", "default_character_set_name", "sql_path").map { col(it) }) { s ->
        s.schemaNames().filter { n -> val cur = s.currentUserName(); s.db.isSuper(cur) || ownerName(s.db.schemaOwner(n)) in s.db.inheritedRoles(cur) || "UC".any { l -> s.grants.holds(cur, 'n', s.db.schemaOwner(n), s.db.schemaAcls[n], l) } }.map { arrayOf<Any?>(s.databaseName, it, ownerName(s.db.schemaOwner(it)), null, null, null, null) }
    }

    private val infoTableConstraints = info("table_constraints", listOf("constraint_catalog", "constraint_schema", "constraint_name", "table_catalog", "table_schema", "table_name", "constraint_type", "is_deferrable", "initially_deferred", "enforced").map { col(it) }) { s ->
        s.db.allTables().filter { !s.isOtherTemp(it.schema) }.flatMap { t ->
            t.constraints.filter { !it.isIndex }.map { arrayOf<Any?>(s.databaseName, t.schema, it.name, s.databaseName, t.schema, t.name, if (it.primary) "PRIMARY KEY" else "UNIQUE", yesNo(it.deferrable), yesNo(it.deferrable && it.initiallyDeferred), "YES") } +
            t.foreignKeys.map { arrayOf<Any?>(s.databaseName, t.schema, it.name, s.databaseName, t.schema, t.name, "FOREIGN KEY", yesNo(it.deferrable), yesNo(it.deferrable && it.initiallyDeferred), "YES") } +
            t.checks.map { arrayOf<Any?>(s.databaseName, t.schema, it.name, s.databaseName, t.schema, t.name, "CHECK", "NO", "NO", "YES") } +
            (if (s.engine.version.major >= 18) t.notNullNames.values.map { arrayOf<Any?>(s.databaseName, t.schema, it, s.databaseName, t.schema, t.name, "CHECK", "NO", "NO", "YES") } else emptyList())
        }
    }

    private val infoKeyColumns = info("key_column_usage", listOf("constraint_catalog", "constraint_schema", "constraint_name", "table_catalog", "table_schema", "table_name", "column_name").map { col(it) } + listOf(col("ordinal_position", Int4), col("position_in_unique_constraint", Int4))) { s ->
        s.db.allTables().filter { !s.isOtherTemp(it.schema) }.flatMap { t ->
            t.constraints.filter { !it.isIndex }.flatMap { c -> c.columns.mapIndexed { i, ci -> arrayOf<Any?>(s.databaseName, t.schema, c.name, s.databaseName, t.schema, t.name, t.columns[ci].name, i + 1, null) } } +
            t.foreignKeys.flatMap { fk -> fk.columns.mapIndexed { i, ci -> arrayOf<Any?>(s.databaseName, t.schema, fk.name, s.databaseName, t.schema, t.name, t.columns[ci].name, i + 1, i + 1) } }
        }
    }

    private fun yesNo(b: Boolean) = if (b) "YES" else "NO"
    private fun rule(a: FkAction) = a.name.replace('_', ' ')

    /** The columns constraints use: a key's own, a foreign key's referenced ones (listed under the referenced table), a CHECK's referenced ones. */
    private val infoConstraintColumns = info("constraint_column_usage", listOf("table_catalog", "table_schema", "table_name", "column_name", "constraint_catalog", "constraint_schema", "constraint_name").map { col(it) }) { s ->
        s.db.allTables().filter { !s.isOtherTemp(it.schema) }.flatMap { t ->
            t.constraints.filter { !it.isIndex }.flatMap { c -> c.columns.map { ci -> arrayOf<Any?>(s.databaseName, t.schema, t.name, t.columns[ci].name, s.databaseName, t.schema, c.name) } } +
            t.foreignKeys.flatMap { fk -> fk.refColumns.map { ci -> arrayOf<Any?>(s.databaseName, fk.refTable.schema, fk.refTable.name, fk.refTable.columns[ci].name, s.databaseName, t.schema, fk.name) } } +
            t.checks.flatMap { ck -> (s.queries.columnRefs(ck.expr, Queries.scopeOf(t, null)) ?: emptySet()).sorted().map { ci -> arrayOf<Any?>(s.databaseName, t.schema, t.name, t.columns[ci].name, s.databaseName, t.schema, ck.name) } } +
            (if (s.engine.version.major >= 18) t.notNullNames.map { (column, cname) -> arrayOf<Any?>(s.databaseName, t.schema, t.name, column, s.databaseName, t.schema, cname) } else emptyList())
        }
    }

    private val infoConstraintTables = info("constraint_table_usage", listOf("table_catalog", "table_schema", "table_name", "constraint_catalog", "constraint_schema", "constraint_name").map { col(it) }) { s ->
        s.db.allTables().filter { !s.isOtherTemp(it.schema) }.flatMap { t ->
            t.constraints.filter { !it.isIndex }.map { c -> arrayOf<Any?>(s.databaseName, t.schema, t.name, s.databaseName, t.schema, c.name) } +
            t.foreignKeys.map { fk -> arrayOf<Any?>(s.databaseName, fk.refTable.schema, fk.refTable.name, s.databaseName, t.schema, fk.name) }
        }
    }

    private val infoReferentialConstraints = info("referential_constraints", listOf("constraint_catalog", "constraint_schema", "constraint_name", "unique_constraint_catalog", "unique_constraint_schema", "unique_constraint_name", "match_option", "update_rule", "delete_rule").map { col(it) }) { s ->
        s.db.allTables().filter { !s.isOtherTemp(it.schema) }.flatMap { t ->
            t.foreignKeys.map { fk -> arrayOf<Any?>(s.databaseName, t.schema, fk.name, s.databaseName, fk.refTable.schema, fk.refTable.constraints.firstOrNull { !it.isIndex && it.columns == fk.refColumns }?.name, "NONE", rule(fk.onUpdate), rule(fk.onDelete)) }
        }
    }

    private val infoCheckConstraints = info("check_constraints", listOf("constraint_catalog", "constraint_schema", "constraint_name", "check_clause").map { col(it) }) { s ->
        s.db.allTables().filter { !s.isOtherTemp(it.schema) }.flatMap { t -> t.checks.map { ck -> arrayOf<Any?>(s.databaseName, t.schema, ck.name, Deparse.expr(ck.expr).let { d -> if (s.engine.version.isAtLeast17) d else "($d)" }) } +
            (if (s.engine.version.major >= 18) t.notNullNames.map { (column, cname) -> arrayOf<Any?>(s.databaseName, t.schema, cname, "${Library.quoteIdent(column)} IS NOT NULL") } else emptyList()) }
    }

    private val infoViewTables = info("view_table_usage", listOf("view_catalog", "view_schema", "view_name", "table_catalog", "table_schema", "table_name").map { col(it) }) { s ->
        s.db.allViews().filter { !s.isOtherTemp(it.schema) }.flatMap { v -> v.dependsOn.filter { it is Table || it is View }.map { d -> arrayOf<Any?>(s.databaseName, v.schema, v.name, s.databaseName, d.schema, d.name) } }
    }

    private val infoTriggers = info("triggers", listOf("trigger_catalog", "trigger_schema", "trigger_name", "event_manipulation", "event_object_catalog", "event_object_schema", "event_object_table").map { col(it) } + listOf(col("action_order", Int4)) +
        listOf("action_condition", "action_statement", "action_orientation", "action_timing", "action_reference_old_table", "action_reference_new_table", "action_reference_old_row", "action_reference_new_row", "created").map { col(it) }) { s ->
        val out = ArrayList<Array<Any?>>()
        fun add(r: Relation, triggers: List<TriggerDef>) {
            for (d in triggers) for (ev in listOf("INSERT", "DELETE", "UPDATE").filter { it in d.events }) {
                // the position among the triggers of this table with the same event, timing and orientation, in name order
                val order = triggers.filter { ev in it.events && it.timing == d.timing && it.forEachRow == d.forEachRow }.sortedBy { it.name }.indexOf(d) + 1
                val args = d.args.joinToString(", ") { "'" + it.replace("'", "''") + "'" }
                out += arrayOf<Any?>(s.databaseName, r.schema, d.name, ev, s.databaseName, r.schema, r.name, order, d.whenText, "EXECUTE FUNCTION " + d.function.name + "(" + args + ")",
                    if (d.forEachRow) "ROW" else "STATEMENT", if (d.timing == "INSTEAD") "INSTEAD OF" else d.timing, null, null, null, null, null)
            }
        }
        for (t in s.db.allTables().filter { !s.isOtherTemp(it.schema) }) add(t, t.triggers.toList())
        for (v in s.db.allViews().filter { !s.isOtherTemp(it.schema) }) add(v, v.triggers.toList())
        out
    }

    private val pgIndexes = VirtualRelation("pg_catalog", "pg_indexes", listOf(col("schemaname", Name), col("tablename", Name), col("indexname", Name), col("tablespace", Name), col("indexdef"))) { s ->
        indexes(s).map { ix -> arrayOf<Any?>(ix.table.schema, ix.table.name, ix.name, null, s.indexDefinition(indexOid(s, ix))) }
    }

    private fun micros(v: Long): PgTimestamp? = if (v == 0L) null else PgTimestamp(v)

    private val statActivity = VirtualRelation("pg_catalog", "pg_stat_activity", listOf(col("datid", oid), col("datname", Name), col("pid", Int4), col("leader_pid", Int4), col("usesysid", oid), col("usename", Name), col("application_name"),
        col("client_addr"), col("client_hostname"), col("client_port", Int4), col("backend_start", Timestamptz), col("xact_start", Timestamptz), col("query_start", Timestamptz), col("state_change", Timestamptz),
        col("wait_event_type"), col("wait_event"), col("state"), col("backend_xid", Oid), col("backend_xmin", Oid), col("query_id", Int8), col("query"), col("backend_type"))) { s ->
        s.db.sessions.values.sortedBy { it.pid }.map { o ->
            val waiting = o.waitingForXid != 0L || o.advisoryWait != null || o.tableWait != null
            if (!s.enforce.maySeeActivity(o)) return@map arrayOf<Any?>(5L, s.databaseName, o.pid, null, 10L, o.userName, "", null, null, null, null, null, null, null, null, null, null, null, null, null, "<insufficient privilege>", "client backend")
            arrayOf<Any?>(5L, s.databaseName, o.pid, null, 10L, o.userName, o.settings["application_name"] ?: "", "127.0.0.1", null, -1, null, if (o.transactionActive) micros(o.xactStartMicros) else null, micros(o.queryStartMicros), micros(o.queryStartMicros),
                if (o.safeSnapshotWait) "IPC" else if (waiting) "Lock" else null, if (o.safeSnapshotWait) "SafeSnapshot" else if (o.advisoryWait != null) "advisory" else if (o.tableWait != null) "relation" else if (waiting) "transactionid" else null, o.activityState, if (o.transactionActive && o.topXid != 0L) o.topXid else null, null, null, o.lastQuery, "client backend")
        }
    }

    private val locks = VirtualRelation("pg_catalog", "pg_locks", listOf(col("locktype"), col("database", oid), col("relation", oid), col("page", Int4), col("tuple", Int2), col("virtualxid"), col("transactionid", oid), col("classid", oid), col("objid", oid),
        col("objsubid", Int2), col("virtualtransaction"), col("pid", Int4), col("mode"), col("granted", Bool), col("fastpath", Bool), col("waitstart", Timestamptz))) { s ->
        val out = ArrayList<Array<Any?>>()
        for (o in s.db.sessions.values.sortedBy { it.pid }) {
            if (o.transactionActive && o.topXid != 0L) out += arrayOf<Any?>("transactionid", null, null, null, null, null, o.topXid, null, null, null, "${o.pid}/${o.topXid}", o.pid, "ExclusiveLock", true, false, null)
            if (o.waitingForXid != 0L) out += arrayOf<Any?>("transactionid", null, null, null, null, null, o.waitingForXid, null, null, null, "${o.pid}/${o.topXid}", o.pid, "ShareLock", false, false, null)
            o.advisoryWait?.let { w -> out += arrayOf<Any?>("advisory", 5L, null, null, null, null, null, w.key.classId, w.key.objId, w.key.objSubId.toShort(), "${o.pid}/0", o.pid, if (w.shared) "ShareLock" else "ExclusiveLock", false, false, null) }
            o.tableWait?.let { w -> out += arrayOf<Any?>("relation", 5L, w.relation, null, null, null, null, null, null, null, "${o.pid}/${o.topXid}", o.pid, w.mode.pgName, false, false, null) }
        }
        for ((pid, tg) in s.db.ssi.snapshot()) out += arrayOf<Any?>(when (tg) { is Ssi.Target.Relation -> "relation"; is Ssi.Target.Page -> "page"; is Ssi.Target.Tuple -> "tuple" }, 5L, tg.rel,
            (tg as? Ssi.Target.Page)?.page ?: (tg as? Ssi.Target.Tuple)?.page, (tg as? Ssi.Target.Tuple)?.item?.toShort(), null, null, null, null, null, "$pid/1", pid, "SIReadLock", true, false, null)
        for ((rel, h) in s.db.tableLocks.snapshot()) out += arrayOf<Any?>("relation", 5L, rel, null, null, null, null, null, null, null, "${h.pid}/${h.xid}", h.pid, h.mode.pgName, true, false, null)
        for ((k, h, _) in s.db.advisory.snapshot()) out += arrayOf<Any?>("advisory", 5L, null, null, null, null, null, k.classId, k.objId, k.objSubId.toShort(), "${h.pid}/0", h.pid, if (h.shared) "ShareLock" else "ExclusiveLock", true, false, null)
        out
    }

    private val pgStatsRel = VirtualRelation("pg_catalog", "pg_stats", listOf(col("schemaname"), col("tablename"), col("attname"), col("inherited", Bool), col("null_frac", Float4), col("avg_width", Int4), col("n_distinct", Float4),
        col("most_common_vals"), col("most_common_freqs", ArrayType(Float4)), col("histogram_bounds"), col("correlation", Float4), col("most_common_elems"), col("most_common_elem_freqs", ArrayType(Float4)), col("elem_count_histogram", ArrayType(Float4)))) { s ->
        val out = ArrayList<Array<Any?>>()
        for (t in s.db.allTables().sortedWith(compareBy({ it.schema }, { it.name }))) {
            if (t.stats.isEmpty() || !canSee(s, t, 'r', "r")) continue
            for (c in t.columns) { val st = t.stats[c.name] ?: continue
                val arr = ArrayType(c.type)
                out += arrayOf<Any?>(t.schema, t.name, c.name, false, st.nullFrac, st.avgWidth, st.nDistinct,
                    if (st.mcvValues.isEmpty()) null else arr.format(st.mcvValues, s.session), if (st.mcvFreqs.isEmpty()) null else st.mcvFreqs,
                    if (st.histogram.isEmpty()) null else arr.format(st.histogram, s.session), st.correlation, null, null, null) }
        }
        out
    }

    private val pgLargeObjectMetadata = VirtualRelation("pg_catalog", "pg_largeobject_metadata", listOf(col("oid", oid), col("lomowner", oid), col("lomacl", aclArr))) { s ->
        s.db.largeObjects.objects.values.sortedBy { it.oid }.map { o -> arrayOf<Any?>(o.oid, s.db.roleOid(o.owner), null) }
    }
    private val pgLargeObject = VirtualRelation("pg_catalog", "pg_largeobject", listOf(col("loid", oid), col("pageno", Int4), col("data", Bytea))) { s ->
        s.db.largeObjects.objects.values.sortedBy { it.oid }.flatMap { o -> val d = o.data; (0 until (d.size + 2047) / 2048).map { pg -> arrayOf<Any?>(o.oid, pg, d.copyOfRange(pg * 2048, minOf(d.size, pg * 2048 + 2048))) } }
    }
    private val registryOnly = listOf("pg_amop", "pg_amproc", "pg_conversion", "pg_event_trigger", "pg_opclass", "pg_opfamily",
        "pg_shdescription", "pg_subscription", "pg_subscription_rel", "pg_tablespace", "pg_ts_config_map", "pg_ts_dict", "pg_ts_parser", "pg_ts_template", "pg_init_privs", "pg_seclabel", "pg_shseclabel",
        "pg_transform").map { RegistryBackedRelation(it) }

    // ---- foreign-data wrappers, servers and user mappings (plan M10 W10) --------------------------------------------------

    /** An option list as the catalogs store it: `name=value` strings, NULL for none. */
    private fun optionStrings(options: List<Pair<String, String>>): List<String>? =
        options.takeIf { it.isNotEmpty() }?.map { "${it.first}=${it.second}" }

    private val pgForeignDataWrapper = RegistryBackedRelation("pg_foreign_data_wrapper") { s, _ ->
        s.db.foreign.wrappers().map { wrapper ->
            mapOf(
                "oid" to s.db.oidOf(wrapper), "fdwname" to wrapper.name, "fdwowner" to ownerOid(s, wrapper.owner),
                "fdwhandler" to 0L, "fdwvalidator" to 0L, "fdwacl" to aclText(wrapper.acl), "fdwoptions" to optionStrings(wrapper.options),
            )
        }
    }

    private val pgForeignServer = RegistryBackedRelation("pg_foreign_server") { s, _ ->
        s.db.foreign.servers().map { server ->
            mapOf(
                "oid" to s.db.oidOf(server), "srvname" to server.name, "srvowner" to ownerOid(s, server.owner),
                "srvfdw" to s.db.oidOf(server.wrapper), "srvtype" to server.type, "srvversion" to server.version,
                "srvacl" to aclText(server.acl), "srvoptions" to optionStrings(server.options),
            )
        }
    }

    private val pgPublication = RegistryBackedRelation("pg_publication") { s, _ ->
        s.db.publications.all().map { p ->
            mapOf(
                "oid" to s.db.oidOf(p), "pubname" to p.name, "pubowner" to ownerOid(s, p.owner), "puballtables" to p.allTables,
                "pubinsert" to p.insert, "pubupdate" to p.update, "pubdelete" to p.delete, "pubtruncate" to p.truncate,
                "pubviaroot" to p.viaRoot, "pubgencols" to if (p.storedGenerated) "s" else "n", "puballsequences" to false,
            )
        }
    }

    private val pgPublicationRel = RegistryBackedRelation("pg_publication_rel") { s, _ ->
        s.db.publications.all().flatMap { p ->
            p.tables.map { t ->
                val spec = p.specs[t]
                val attrs = spec?.columns?.map { name -> t.attnum(t.columnIndex(name)).toShort() }
                mapOf(
                    "oid" to s.db.oidOf(p to t), "prpubid" to s.db.oidOf(p), "prrelid" to relOid(s, t),
                    "prqual" to spec?.let { s.publications.filterText(t, it) }, "prattrs" to attrs?.let { VectorType.of(it) },
                )
            }
        }
    }

    private val pgPublicationNamespace = RegistryBackedRelation("pg_publication_namespace") { s, _ ->
        s.db.publications.all().flatMap { p ->
            p.schemas.map { schema ->
                mapOf("oid" to s.db.oidOf(p to schema), "pnpubid" to s.db.oidOf(p), "pnnspid" to namespaceOid(schema))
            }
        }
    }

    private val pgPublicationTables = VirtualRelation(
        "pg_catalog", "pg_publication_tables",
        listOf(col("pubname", Name), col("schemaname", Name), col("tablename", Name), col("attnames", ArrayType(Name)), col("rowfilter")),
    ) { s ->
        s.db.publications.all().flatMap { p ->
            s.publications.listed(p).map { t ->
                val spec = s.publications.specOf(p, t)
                val names = spec?.columns ?: t.columns.filter { it.generated == null || p.storedGenerated }.map { it.name }
                arrayOf<Any?>(p.name, t.schema, t.name, names, spec?.let { s.publications.filterText(t, it) })
            }
        }
    }

    private val pgForeignTable = RegistryBackedRelation("pg_foreign_table") { s, _ ->
        s.db.allTables().filter { it.foreignServer != null }.mapNotNull { table ->
            table.foreignServer?.let { server ->
                mapOf("ftrelid" to relOid(s, table), "ftserver" to s.db.oidOf(server), "ftoptions" to optionStrings(table.foreignOptions))
            }
        }
    }

    private fun mappedRoleOid(s: EngineSession, user: String): Long = if (user.isEmpty()) 0L else roleOid(s, user)

    private val pgUserMapping = RegistryBackedRelation("pg_user_mapping") { s, _ ->
        s.db.foreign.mappings().map { mapping ->
            mapOf(
                "oid" to s.db.oidOf(mapping), "umuser" to mappedRoleOid(s, mapping.user),
                "umserver" to s.db.oidOf(mapping.server), "umoptions" to optionStrings(mapping.options),
            )
        }
    }

    /** The mappings with their options shown only to the server's owner and the mapped role (the options hold passwords). */
    private val pgUserMappings = VirtualRelation(
        "pg_catalog", "pg_user_mappings",
        listOf(col("umid", oid), col("srvid", oid), col("srvname", Name), col("umuser", oid), col("usename", Name), col("umoptions", ArrayType(Text))),
    ) { s ->
        s.db.foreign.mappings().map { mapping ->
            val who = s.enforce.role()
            val sees = !s.enforce.active() || who == mapping.server.owner || who == mapping.user || mapping.server.owner in s.db.inheritedRoles(who)
            arrayOf<Any?>(
                s.db.oidOf(mapping), s.db.oidOf(mapping.server), mapping.server.name, mappedRoleOid(s, mapping.user),
                mapping.user.ifEmpty { "public" }, if (sees) optionStrings(mapping.options) else null,
            )
        }
    }

    /** The oid of a catalog table or view (`pg_class`, `pg_proc`, ...) in the major this process runs as. */
    fun catalogRelationOid(name: String): Long = catalogOids.getOrPut(PostgresVersion.default.major) {
        val rows = RegistryTypes.rows("pg_class", PostgresVersion.default.major); val cols = RegistryTypes.columns("pg_class", PostgresVersion.default.major).map { it.name }
        val o = cols.indexOf("oid"); val n = cols.indexOf("relname")
        rows.associate { it[n] as String to it[o] as Long }
    }[name] ?: 0L
    private val catalogOids = java.util.concurrent.ConcurrentHashMap<Int, Map<String, Long>>()

    /** `CREATE INDEX ...` for an index of a catalog table (`pg_class_oid_index`), from the registry rows; or the name of its [column]th key. Null for any other oid. */
    fun catalogIndexDefinition(oid: Long, column: Int): String? {
        if (oid >= 16384L) return null
        val major = PostgresVersion.default.major
        fun cols(rel: String) = RegistryTypes.columns(rel, major).map { it.name }
        val ic = cols("pg_index"); val ix = RegistryTypes.rows("pg_index", major).firstOrNull { it[ic.indexOf("indexrelid")] == oid } ?: return null
        val cc = cols("pg_class"); val classes = RegistryTypes.rows("pg_class", major)
        fun className(id: Any?) = classes.firstOrNull { it[cc.indexOf("oid")] == id }?.get(cc.indexOf("relname")) as String
        val ac = cols("pg_attribute"); val attrs = RegistryTypes.rows("pg_attribute", major)
        val table = ix[ic.indexOf("indrelid")]
        val keys = (ix[ic.indexOf("indkey")] as List<*>).map { n -> attrs.first { it[ac.indexOf("attrelid")] == table && (it[ac.indexOf("attnum")] as Number).toInt() == (n as Number).toInt() }[ac.indexOf("attname")] as String }
        if (column > 0) return keys.getOrNull(column - 1)
        return "CREATE " + (if (ix[ic.indexOf("indisunique")] == true) "UNIQUE " else "") + "INDEX " + className(oid) + " ON pg_catalog." + className(table) + " USING btree (" + keys.joinToString(", ") + ")"
    }

    /** The name of a catalog table, view or index by its oid (`regclass` output of `pg_catalog.pg_proc`), or null. */
    fun catalogRelationName(oid: Long): String? {
        if (oid >= 16384L) return null
        val major = PostgresVersion.default.major
        val cols = RegistryTypes.columns("pg_class", major).map { it.name }
        val o = cols.indexOf("oid"); val n = cols.indexOf("relname"); val ns = cols.indexOf("relnamespace")
        val r = RegistryTypes.rows("pg_class", major).firstOrNull { it[o] == oid } ?: return null
        return (if (r[ns] == 11L) "pg_catalog" else "information_schema") + "." + r[n]
    }

    /** The sequences: their start, step, limits and type, one row for each. */
    private val pgSequence = VirtualRelation("pg_catalog", "pg_sequence", listOf(col("seqrelid", oid), col("seqtypid", oid), col("seqstart", Int8), col("seqincrement", Int8), col("seqmax", Int8), col("seqmin", Int8), col("seqcache", Int8), col("seqcycle", Bool))) { s ->
        s.db.allSequences().map { (_, q) ->
            arrayOf<Any?>(s.db.oidOf(q), when (q.dataType) { "smallint" -> 21L; "integer" -> 23L; else -> 20L }, q.start, q.increment, q.max, q.min, q.cache, q.cycle)
        }
    }

    /** The range types: the built-in ones (registry) and the ones CREATE TYPE ... AS RANGE made. */
    private val pgRange = RegistryBackedRelation("pg_range") { s, _ ->
        s.db.allCustomRanges().map { r ->
            mapOf("rngtypid" to r.oid.toLong(), "rngsubtype" to typeOidOf(r.subtype), "rngmultitypid" to r.multirange.oid.toLong(), "rngcollation" to 0L, "rngsubopc" to 0L, "rngcanonical" to PgReg(0L, "-"), "rngsubdiff" to PgReg(0L, "-"))
        }
    }

    /** The rules: every view has its one `_RETURN` rule (the built-in views are not listed). */
    private val pgRewrite = RegistryBackedRelation("pg_rewrite") { s, _ ->
        s.db.allViews().map { v -> mapOf("oid" to s.db.oidOf(Pair(v, "rule")), "rulename" to "_RETURN", "ev_class" to s.db.oidOf(v), "ev_type" to "1", "ev_enabled" to "O", "is_instead" to true, "ev_qual" to "<>", "ev_action" to "<>") }
    }

    private val pgRelations = (registryOnly + listOf(pgPublication, pgPublicationRel, pgPublicationNamespace, pgPublicationTables, pgForeignTable, pgForeignDataWrapper, pgForeignServer, pgUserMapping, pgUserMappings, pgRewrite, pgSequence, pgRange, pgAggregate, pgLanguage, pgTsConfig, pgCast, pgOperator, pgCollation, pgStatisticExt, pgStatisticExtData, pgStatsExt, pgPreparedXacts, pgLargeObjectMetadata, pgLargeObject, pgStatsRel, pgPolicy, pgPolicies, pgParameterAcl, pgDefaultAcl, pgAuthMembers, pgAuthid, pgUser, pgShadow, pgGroup, pgTrigger, statActivity, locks, pgIndexes, settings, namespaces, roles, pgMatviews, pgExtension, dbRoleSetting, pgSequences, pgAvailableExtensions, pgAvailableExtensionVersions, pgCursors, pgPreparedStatements, pgPartitioned, pgInherits, types, classes, attributes, attrdefs, indexRel, constraints, descriptions, depends, procs, am, databases, pgViews, pgTables, pgEnum)).associateBy { it.name }
    // ---- information_schema views of foreign data -------------------------------------------------------------------------------

    /** Is the session's role [role] or a member of it (pg_has_role(role, 'USAGE'))? Everything is visible when privileges are not enforced. */
    private fun actsAs(s: EngineSession, role: String): Boolean {
        if (!s.enforce.active()) return true
        val me = s.enforce.role()
        return me == role.ifEmpty { "postgres" } || role.ifEmpty { "postgres" } in s.db.inheritedRoles(me)
    }

    private fun hasUsage(s: EngineSession, holder: AclHolder, kind: Char): Boolean =
        !s.enforce.active() || s.grants.holds(s.enforce.role(), kind, holder.owner.ifEmpty { "postgres" }, holder.acl, 'U')

    private fun wrapperVisible(s: EngineSession, wrapper: ForeignDataWrapper) = actsAs(s, wrapper.owner) || hasUsage(s, wrapper, 'F')
    private fun serverVisible(s: EngineSession, server: ForeignServer) = actsAs(s, server.owner) || hasUsage(s, server, 'V')

    private fun mappingVisible(s: EngineSession, mapping: UserMapping): Boolean {
        val mappedToMe = mapping.user.isEmpty() && actsAs(s, mapping.server.owner) || mapping.user.isNotEmpty() && actsAs(s, mapping.user)
        return mappedToMe || actsAs(s, mapping.server.owner) || hasUsage(s, mapping.server, 'V')
    }

    private fun infoForeignWrappers() = info(
        "foreign_data_wrappers",
        listOf("foreign_data_wrapper_catalog", "foreign_data_wrapper_name", "authorization_identifier", "library_name", "foreign_data_wrapper_language").map { col(it) },
    ) { s ->
        s.db.foreign.wrappers().filter { wrapperVisible(s, it) }
            .map { arrayOf<Any?>(s.databaseName, it.name, ownerName(it.owner), null, "c") }
    }

    private fun infoForeignWrapperOptions() = info(
        "foreign_data_wrapper_options",
        listOf("foreign_data_wrapper_catalog", "foreign_data_wrapper_name", "option_name", "option_value").map { col(it) },
    ) { s ->
        s.db.foreign.wrappers().filter { wrapperVisible(s, it) }
            .flatMap { w -> w.options.map { (name, value) -> arrayOf<Any?>(s.databaseName, w.name, name, value) } }
    }

    private fun infoForeignServers() = info(
        "foreign_servers",
        listOf(
            "foreign_server_catalog", "foreign_server_name", "foreign_data_wrapper_catalog", "foreign_data_wrapper_name",
            "foreign_server_type", "foreign_server_version", "authorization_identifier",
        ).map { col(it) },
    ) { s ->
        s.db.foreign.servers().filter { serverVisible(s, it) }.map {
            arrayOf<Any?>(s.databaseName, it.name, s.databaseName, it.wrapper.name, it.type, it.version, ownerName(it.owner))
        }
    }

    private fun infoForeignServerOptions() = info(
        "foreign_server_options",
        listOf("foreign_server_catalog", "foreign_server_name", "option_name", "option_value").map { col(it) },
    ) { s ->
        s.db.foreign.servers().filter { serverVisible(s, it) }
            .flatMap { v -> v.options.map { (name, value) -> arrayOf<Any?>(s.databaseName, v.name, name, value) } }
    }

    private fun infoUserMappings() = info(
        "user_mappings",
        listOf("authorization_identifier", "foreign_server_catalog", "foreign_server_name").map { col(it) },
    ) { s ->
        s.db.foreign.mappings().filter { mappingVisible(s, it) }
            .map { arrayOf<Any?>(it.user.ifEmpty { "PUBLIC" }, s.databaseName, it.server.name) }
    }

    private fun infoUserMappingOptions() = info(
        "user_mapping_options",
        listOf("authorization_identifier", "foreign_server_catalog", "foreign_server_name", "option_name", "option_value").map { col(it) },
    ) { s ->
        s.db.foreign.mappings().filter { mappingVisible(s, it) }.flatMap { m ->
            val shown = actsAs(s, m.server.owner) || m.user.isNotEmpty() && actsAs(s, m.user)
            m.options.map { (name, value) ->
                arrayOf<Any?>(m.user.ifEmpty { "PUBLIC" }, s.databaseName, m.server.name, name, if (shown) value else null)
            }
        }
    }

    private fun foreignTablesVisible(s: EngineSession): List<Table> =
        s.db.allTables().filter { it.foreignServer != null && !s.isOtherTemp(it.schema) && canSee(s, it, 'r', Acls.relationAll) }

    private fun infoForeignTables() = info(
        "foreign_tables",
        listOf("foreign_table_catalog", "foreign_table_schema", "foreign_table_name", "foreign_server_catalog", "foreign_server_name").map { col(it) },
    ) { s ->
        foreignTablesVisible(s).mapNotNull { t ->
            t.foreignServer?.let { arrayOf<Any?>(s.databaseName, t.schema, t.name, s.databaseName, it.name) }
        }
    }

    private fun infoForeignTableOptions() = info(
        "foreign_table_options",
        listOf("foreign_table_catalog", "foreign_table_schema", "foreign_table_name", "option_name", "option_value").map { col(it) },
    ) { s ->
        foreignTablesVisible(s).flatMap { t ->
            t.foreignOptions.map { (name, value) -> arrayOf<Any?>(s.databaseName, t.schema, t.name, name, value) }
        }
    }

    private fun infoColumnOptions() = info(
        "column_options",
        listOf("table_catalog", "table_schema", "table_name", "column_name", "option_name", "option_value").map { col(it) },
    ) { s ->
        foreignTablesVisible(s).flatMap { t ->
            t.columns.flatMap { column ->
                t.columnForeignOptions[column.name].orEmpty().map { (name, value) ->
                    arrayOf<Any?>(s.databaseName, t.schema, t.name, column.name, name, value)
                }
            }
        }
    }

    private val infoForeign: List<Relation> = listOf(
        infoForeignWrappers(), infoForeignWrapperOptions(), infoForeignServers(), infoForeignServerOptions(),
        infoUserMappings(), infoUserMappingOptions(), infoForeignTables(), infoForeignTableOptions(), infoColumnOptions(),
    )

    /** The views Lethe fills only in part get the server's columns; the ones about things Lethe has none of (foreign data) are empty. */
    private val infoShaped = setOf(
        "columns", "domains", "routines", "table_constraints", "views", "foreign_data_wrappers", "foreign_data_wrapper_options",
        "foreign_servers", "foreign_server_options", "user_mappings", "user_mapping_options",
        "foreign_tables", "foreign_table_options", "column_options",
    )
    private val infoEmpty = listOf(
        "_pg_foreign_data_wrappers", "_pg_foreign_servers", "_pg_foreign_table_columns", "_pg_foreign_tables", "_pg_user_mappings",
        "transforms",
    )
    private val infoRelations = (listOf<Relation>(infoTables, infoColumns, infoViews, infoDomains, infoDomainConstraints, infoSequences, infoSchemata, infoTablePrivileges, infoRoleTableGrants, infoColumnPrivileges, infoRoleColumnGrants, infoUsagePrivileges, infoRoleUsageGrants, infoRoutines, infoRoutinePrivileges, infoRoleRoutineGrants, infoUdtPrivileges, infoRoleUdtGrants, infoApplicableRoles, infoEnabledRoles, infoTableConstraints, infoKeyColumns, infoConstraintColumns, infoConstraintTables, infoReferentialConstraints, infoCheckConstraints, infoViewTables, infoTriggers).map { if (it.name in infoShaped) InformationSchemaView(it.name, it) else it } + infoForeign.map { InformationSchemaView(it.name, it) } + infoEmpty.map { InformationSchemaView(it, null) }).associateBy { it.name }

    fun relation(schema: String, name: String): Relation? = when (schema) { "pg_catalog" -> pgRelations[name]; "information_schema" -> infoRelations[name]; else -> null }
}
