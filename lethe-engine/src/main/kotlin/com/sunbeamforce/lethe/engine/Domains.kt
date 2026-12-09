// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Statement as S

/** The value of [inner] after the checks of [domain] (a cast to the domain); typed as the domain's base type. */
internal class BDomainCheck(val inner: Bound, val domain: DomainType) : Bound(domain.base) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? { val v = inner.eval(row, ctx); (ctx.env as EngineSession).domains.validate(domain, v, ctx); return v }
}

/** Domains (`CREATE DOMAIN`): the checks that run when a value is stored in a domain column or cast to a domain, and the DDL. */
internal class Domains(private val s: EngineSession, private val ddl: Ddl) {
    private val db get() = s.db

    // ---- checking values -----------------------------------------------------------------------------------------------------------

    private fun bound(d: DomainType, c: DomainCheck): Bound {
        (c.compiled as? Pair<*, *>)?.let { if (it.first === d.base) return it.second as Bound }
        val an = Analyzer(s.session)
        val b = an.boolean(an.bind(c.expr, Scope(listOf(ScopeColumn(null, "value", d.base, 0)))))
        c.compiled = d.base to b
        return b
    }

    /** Throws the error PostgreSQL gives when [value] is not allowed by [d] (or a domain it is built on). */
    fun validate(d: DomainType, value: Any?, ctx: EvalContext) {
        for (x in d.chain.asReversed()) {
            if (value == null && x.notNull) throw PgException(SqlState.NOT_NULL_VIOLATION, "domain ${x.name} does not allow null values").withDatatype(x.schema, x.name)
            for (c in x.checks) if (bound(d, c).eval(arrayOf(value), ctx) == false)
                throw PgException(SqlState.CHECK_VIOLATION, "value for domain ${x.name} violates check constraint \"${c.name}\"").withDatatype(x.schema, x.name).onConstraint(x.schema, null, c.name)
        }
    }

    // ---- CREATE / ALTER / DROP DOMAIN ----------------------------------------------------------------------------------------------

    private fun taken(schema: String, name: String) = db.enumTypeIn(schema, name) != null || db.domainIn(schema, name) != null || db.table(schema, name) != null || db.view(schema, name) != null

    private fun checkName(d: DomainType, wanted: String?): String {
        if (wanted != null) { if (d.checks.any { it.name == wanted }) throw PgException("42710", "constraint \"$wanted\" for domain ${d.name} already exists"); return wanted }
        var n = "${d.name}_check"; var i = 0
        while (d.checks.any { it.name == n }) { i++; n = "${d.name}_check$i" }
        return n
    }

    fun create(st: S.CreateDomain): Result {
        val schema = s.createSchemaOf(st.name)
        if (taken(schema, st.name.name)) throw PgException("42710", "type \"${st.name.name}\" already exists")
        val resolved = TypeSupport.resolve(st.type)
        val parent = resolved as? DomainType
        val d = DomainType(db.allocateOid(), schema, st.name.name, TypeSupport.unwrap(resolved).let { if (it is ArrayType) it else it }, parent)
        d.notNull = st.notNull
        st.default?.let { e ->
            if (!(e is com.sunbeamforce.lethe.sql.Expr.Const && e.kind == com.sunbeamforce.lethe.sql.Expr.Const.Kind.NULL)) { val an = Analyzer(s.session); an.coerce(an.bind(e, Scope.EMPTY), d.base, assignment = true, what = "domain default"); d.default = e }
        }
        for (c in st.checks) { val ck = DomainCheck(checkName(d, c.name), c.expr); d.checks += ck; bound(d, ck) }
        d.createdBy = s.topXid
        db.addDomain(d); s.undo += { db.dropDomain(d) }
        return Result.Command("CREATE DOMAIN")
    }

    /** Columns declared with [d] or a domain built on it: table, column index. */
    private fun usedBy(d: DomainType): List<Pair<Table, Int>> =
        db.allTables().flatMap { t -> t.columns.mapIndexedNotNull { i, c -> if (c.domain?.chain?.any { it === d } == true) t to i else null } }

    private fun existingValuesViolate(d: DomainType, test: (Any?) -> Boolean, what: String) {
        val ctx = EvalContext(emptyArray(), s)
        val snap = s.snapshot()
        for ((t, i) in usedBy(d)) for (v in t.data.scan()) if (v.visibleTo(snap) && !test(v.values[i]))
            throw PgException(if (what == "null") SqlState.NOT_NULL_VIOLATION else SqlState.CHECK_VIOLATION,
                if (what == "null") "column \"${t.columns[i].name}\" of table \"${t.name}\" contains null values" else "column \"${t.columns[i].name}\" of table \"${t.name}\" contains values that violate the new constraint")
    }

    fun alter(st: S.AlterDomain): Result {
        val schema = s.schemaOf(st.name)
        val d = db.domainIn(schema, st.name.name) ?: throw PgException(if (db.enumTypeIn(schema, st.name.name) != null) "42809" else SqlState.UNDEFINED_OBJECT, if (db.enumTypeIn(schema, st.name.name) != null) "\"${st.name.name}\" is not a domain" else "type \"${st.name.name}\" does not exist")
        when (val a = st.action) {
            is S.DomainAction.SetDefault -> {
                val before = d.default
                val an = Analyzer(s.session); an.coerce(an.bind(a.expr, Scope.EMPTY), d.base, assignment = true, what = "domain default")
                d.default = a.expr.takeIf { !(it is com.sunbeamforce.lethe.sql.Expr.Const && it.kind == com.sunbeamforce.lethe.sql.Expr.Const.Kind.NULL) }; s.undo += { d.default = before }
            }
            S.DomainAction.DropDefault -> { val before = d.default; d.default = null; s.undo += { d.default = before } }
            S.DomainAction.SetNotNull -> {
                if (!d.notNull) { existingValuesViolate(d, { it != null }, "null"); d.notNull = true; s.undo += { d.notNull = false } }
            }
            S.DomainAction.DropNotNull -> { val before = d.notNull; d.notNull = false; s.undo += { d.notNull = before } }
            is S.DomainAction.AddCheck -> {
                val ck = DomainCheck(checkName(d, a.check.name), a.check.expr)
                val b = bound(d, ck)
                val ctx = EvalContext(emptyArray(), s)
                existingValuesViolate(d, { v -> b.eval(arrayOf(v), ctx) != false }, "check")
                d.checks += ck; s.undo += { d.checks.remove(ck) }
            }
            is S.DomainAction.DropConstraint -> {
                val ck = d.checks.firstOrNull { it.name == a.name }
                if (ck == null) { if (a.ifExists) return Result.Command("ALTER DOMAIN"); throw PgException(SqlState.UNDEFINED_OBJECT, "constraint \"${a.name}\" of domain \"${d.name}\" does not exist") }
                d.checks.remove(ck); s.undo += { d.checks.add(ck) }
            }
        }
        return Result.Command("ALTER DOMAIN")
    }

    fun drop(st: S.DropType): Result {
        for (n in st.names) {
            val schema = s.schemaOf(n)
            val d = db.domainIn(schema, n.name)
            if (d == null) {
                if (db.enumTypeIn(schema, n.name) != null) throw PgException("42809", "\"${n.name}\" is not a domain")
                if (st.ifExists) continue
                throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${n.name}\" does not exist")
            }
            val dependentDomains = db.allDomains().filter { it.parent === d }
            val columns = usedBy(d)
            if ((columns.isNotEmpty() || dependentDomains.isNotEmpty()) && !st.cascade) {
                val first = columns.firstOrNull()
                throw PgException(SqlState.DEPENDENT_OBJECTS_STILL_EXIST, "cannot drop type ${d.name} because other objects depend on it")
                    .withDetail(if (first != null) "column ${first.first.columns[first.second].name} of table ${first.first.name} depends on type ${d.name}" else "type ${dependentDomains.first().name} depends on type ${d.name}")
                    .also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            }
            for (child in dependentDomains) { db.dropDomain(child); s.undo += { db.addDomain(child) } }
            for ((t, i) in columns.sortedByDescending { it.second }) if (db.table(t.schema, t.name) === t) ddl.dropColumn(t, S.AlterCommand.DropColumn(t.columns[i].name, false, true))
            db.dropDomain(d); s.undo += { db.addDomain(d) }
        }
        return Result.Command("DROP DOMAIN")
    }
}
