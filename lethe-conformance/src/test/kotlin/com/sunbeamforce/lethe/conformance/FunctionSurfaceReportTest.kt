// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.sql.Connection
import java.sql.SQLException

/**
 * The function surface report (plan M10, E0.4): every built-in function, aggregate and window function of `pg_catalog` on real PostgreSQL, called with sample arguments on
 * both servers. A function is "internal" when PostgreSQL's own catalogs use it as an operator, aggregate step, type input/output or index support routine; it is
 * "documented" when it carries a description. Volatile functions, ordered-set aggregates and functions with argument types the sampler cannot build are counted as not
 * probed. A report, not a gate: it writes `target/function-surface.json`, the input of `tools/function-coverage.py`.
 */
class FunctionSurfaceReportTest {
    private val lit = HashMap<String, String>().apply {
        for (t in listOf("smallint", "integer", "bigint")) put(t, "1")
        put("real", "1.5"); put("double precision", "1.5"); put("numeric", "1.5")
        for (t in listOf("text", "character varying", "character", "name")) put(t, "'abc'")
        put("boolean", "true"); put("date", "'2020-01-02'"); put("timestamp without time zone", "'2020-01-02 03:04:05'"); put("timestamp with time zone", "'2020-01-02 03:04:05+00'")
        put("interval", "'1 day'"); put("bytea", "'\\x61'"); put("json", "'{\"a\":1}'"); put("jsonb", "'{\"a\":1}'"); put("uuid", "'123e4567-e89b-12d3-a456-426614174000'")
        put("time without time zone", "'03:04:05'"); put("time with time zone", "'03:04:05+00'"); put("oid", "1"); put("inet", "'192.168.1.5'"); put("cidr", "'192.168.1.0/24'")
        put("macaddr", "'08:00:2b:01:02:03'"); put("bit", "B'101'"); put("bit varying", "B'101'"); put("point", "'(1,2)'"); put("box", "'((0,0),(1,1))'"); put("circle", "'<(0,0),1>'")
        put("tsvector", "'a b'"); put("tsquery", "'a & b'"); put("xml", "'<a/>'"); put("money", "'1.50'"); put("int4range", "'[1,5)'"); put("numrange", "'[1,5)'"); put("daterange", "'[2020-01-01,2020-02-01)'")
        put("line", "'{1,2,3}'"); put("lseg", "'((0,0),(1,1))'"); put("path", "'((0,0),(1,1))'"); put("polygon", "'((0,0),(1,0),(1,1))'"); put("regclass", "'pg_class'::regclass"); put("regtype", "'integer'::regtype")
    }
    private fun literal(t: String): String? = if (t.endsWith("[]")) lit[t.removeSuffix("[]")]?.let { e -> val x = if (e.startsWith("'")) e.substring(1, e.length - 1) else e; "'{$x,$x}'" } else lit[t]
    private fun json(s: String) = buildString {
        append('"')
        for (ch in s) when { ch == '\\' -> append("\\\\"); ch == '"' -> append("\\\""); ch < ' ' -> append(' '); else -> append(ch) }
        append('"')
    }
    private fun one(c: Connection, sql: String): String = try {
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) "OK:" + (rs.getString(1) ?: "<null>") else "OK:<no rows>" } }
    } catch (e: SQLException) { "ERR:" + e.sqlState }

    @Test fun report() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val odb = oracle.createDatabase(); val ldb = lethe.createDatabase()
        try {
            val oc = odb.connect(); val lc = ldb.connect()
            data class Fn(val name: String, val kind: String, val retset: Boolean, val volatile: Boolean, val args: String?, val internal: Boolean, val documented: Boolean, val aggKind: String?)
            val fns = oc.createStatement().use { st ->
                st.executeQuery("""
                    select p.proname, p.prokind, p.proretset, p.provolatile = 'v',
                           (select string_agg(format_type(t, null), ',' order by o) from unnest(p.proargtypes::oid[]) with ordinality as x(t, o)),
                           (p.oid in (select oprcode from pg_operator) or p.oid in (select oprrest from pg_operator) or p.oid in (select oprjoin from pg_operator)
                            or p.oid in (select aggtransfn from pg_aggregate) or p.oid in (select aggfinalfn from pg_aggregate) or p.oid in (select aggcombinefn from pg_aggregate)
                            or p.oid in (select amproc from pg_amproc) or p.oid in (select typinput from pg_type) or p.oid in (select typoutput from pg_type)
                            or p.oid in (select typreceive from pg_type) or p.oid in (select typsend from pg_type) or p.oid in (select typmodin from pg_type)
                            or p.oid in (select typmodout from pg_type) or p.oid in (select typanalyze from pg_type)),
                           obj_description(p.oid, 'pg_proc') is not null,
                           (select aggkind::text from pg_aggregate a where a.aggfnoid = p.oid)
                    from pg_proc p where p.pronamespace = 'pg_catalog'::regnamespace and p.prokind in ('f', 'a', 'w') order by 1, 5
                """.trimIndent()).use { rs -> buildList { while (rs.next()) add(Fn(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4), rs.getString(5), rs.getBoolean(6), rs.getBoolean(7), rs.getString(8))) } }
            }
            val rows = ArrayList<String>()
            for (f in fns) {
                val types = f.args?.split(",") ?: emptyList()
                val args = types.map { literal(it) }
                val signature = "${f.name}(${f.args ?: ""})"
                var status: String; var detail = ""
                when {
                    f.volatile -> status = "not-probed-volatile"
                    f.kind == "a" && f.aggKind != "n" -> status = "not-probed-ordered-set"
                    args.any { it == null } -> status = "not-probed-argument-types"
                    else -> {
                        val call = args.zip(types).joinToString(", ") { (l, t) -> "$l::$t" }
                        val sql = when {
                            f.kind == "a" -> { val cols = types.indices.joinToString(", ") { "c$it" }; val vals = args.zip(types).joinToString(", ") { (l, t) -> "$l::$t" }
                                "select pg_catalog.${f.name}(${if (types.isEmpty()) "*" else cols}) from (values ($vals), ($vals)) v(${if (types.isEmpty()) "x" else cols})".let { if (types.isEmpty()) "select pg_catalog.${f.name}(*) from (values (1),(2)) v(x)" else it } }
                            f.kind == "w" -> "select pg_catalog.${f.name}($call) over () from (values (1)) v(x)"
                            f.retset -> "select count(*) from pg_catalog.${f.name}($call)"
                            else -> "select pg_catalog.${f.name}($call)"
                        }
                        val a = one(oc, sql)
                        if (a.startsWith("ERR")) status = "not-probed-sample-rejected"
                        else {
                            val b = one(lc, sql)
                            status = when { b == a -> "same"; b == "ERR:42883" -> "missing"; b.startsWith("ERR") -> "other-error"; else -> "different-value" }
                            detail = if (status == "same") "" else "PostgreSQL ${a.take(60)}; Lethe ${b.take(60)}"
                        }
                    }
                }
                rows += "{\"name\":${json(f.name)},\"signature\":${json(signature)},\"kind\":${json(f.kind)},\"internal\":${f.internal},\"documented\":${f.documented},\"status\":${json(status)},\"detail\":${json(detail)}}"
            }
            File("target").also { it.mkdirs() }.resolve("function-surface.json").writeText("{\"functions\":[" + rows.joinToString(",") + "]}")
            println("FUNCTIONS ${fns.size} functions, aggregates and window functions on the oracle")
            assertTrue(fns.isNotEmpty())
        } finally { odb.close(); ldb.close() }
    }
}
