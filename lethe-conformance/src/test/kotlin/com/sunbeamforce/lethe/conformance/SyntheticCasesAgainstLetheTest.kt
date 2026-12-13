// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.testkit.CaseReport
import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.SqlTarget
import com.sunbeamforce.lethe.testkit.Strictness
import org.junit.jupiter.api.Test
import java.io.File

/** Runs the synthetic corpus on real Postgres 16 and on Lethe and reports every divergence (ADR 0005). Prints; the gate in M1.7 turns it into an assertion on the fixed in-scope list. */
class SyntheticCasesAgainstLetheTest {
    /** The 20 synthetic cases Gate G1 counts (working plan m1-scope-cases (not in this repository)); the other 13 are deferred to M3-M7 and only reported. */
    private val inScope = setOf("partial-unique-index", "on-conflict-do-update", "returning", "identity-and-serial", "generated-columns", "check-and-not-null", "alter-table-forms", "update-from-delete-using",
        "truncate-restart-identity", "copy-and-sequences", "varchar-length", "numeric-and-integers", "boolean-and-casts", "null-ordering-and-sort", "case-and-text-compare", "mixed-case-identifiers",
        "timestamptz-and-zone", "generate-series", "like-escape-and-wildcards", "interval-arithmetic", "for-update-skip-locked", "lookup-and-join-paths", "plain-index-and-pushdown", "dump-style-schema", "views", "enum-types", "with-queries", "aggregate-clauses", "library-functions", "lateral-and-unnest", "window-frames", "window-functions", "date-format", "plpgsql-basics", "plpgsql-control", "do-block-plpgsql", "triggers", "jsonb-operators", "jsonb-functions", "sql-gaps", "m25b-misc", "to-char-numbers", "function-bodies", "domains", "partitions", "cursors", "plpgsql-cursors", "updatable-views", "text-search", "schemas-and-misc", "math-functions", "strings-bytea-dates", "arrays", "row-values", "aggregates", "grouping-sets", "from-forms", "system-helpers", "network-types", "citext", "ranges", "range-operators", "exclusion-constraints", "multiranges-custom-ranges", "bit-strings", "timetz", "money", "system-id-types", "geometric-types", "xml", "evidence-quick-fixes", "settings", "rename-and-dependents", "polymorphic-functions", "function-body-checks", "evidence-medium-fixes", "view-replacement", "xml-tables-and-geometry", "heldout-fixes", "select-into", "temp-tables", "constraint-triggers", "information-schema-views", "key-name-collisions", "sequence-defaults", "constraint-names", "row-level-security", "roles-and-switching", "rename-column-expressions", "readonly-temp-writes", "ownership", "privileges-model", "privileges-metadata", "privileges-enforced", "row-level-security-evaluated", "row-level-security-tenants", "role-ddl", "login-rules", "predefined-roles-and-settings", "privileges-leftovers", "row-level-security-leftovers", "merge", "merge-privileges", "layout", "statistics", "planner-shapes", "planner-shapes-2", "planner-shapes-3", "planner-shapes-4", "planner-shapes-5", "evidence-fixes", "relation-sizes", "planner-join-forms", "planner-forms", "planner-outer-joins")

    private val corpus = listOf("lethe-bench/corpus", "../lethe-bench/corpus", "corpus").map(::File).first { it.exists() }.resolve("synthetic")

    @Test fun report() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val reports = corpus.listFiles { f -> f.extension == "sql" }!!.sortedBy { it.name }.map { f ->
            val dbs = mutableListOf<BenchDatabase>()
            fun t(c: com.sunbeamforce.lethe.bench.Candidate) = object : SqlTarget {
                var db: com.sunbeamforce.lethe.bench.BenchDatabase? = null
                override fun connect() = c.createDatabase().also { dbs += it; db = it }.connect()
                override fun connectAs(role: String) = db!!.connectAs(role)
            }
            try { Differential.diff(f.nameWithoutExtension, f.readText(), t(oracle), t(lethe), Strictness.STRICT).let { r -> r.copy(differences = r.differences.filterNot { d -> KnownGaps.statement(r.name, d.index) }) } }
            catch (e: Exception) { CaseReport(f.nameWithoutExtension, 0, listOf(com.sunbeamforce.lethe.testkit.Difference(0, "(harness)", "harness error", "", e.toString().take(200)))) }
            finally { dbs.forEach { runCatching { it.close() } } }
        }
        val same = reports.count { !it.diverges }
        println("LETHECASES $same of ${reports.size} synthetic cases match Postgres 16 exactly")
        reports.forEach { r -> println("LETHECASES ${r.name}: ${if (r.diverges) "diverges in ${r.differences.size} of ${r.statements} statements; first: [${r.differences.first().rule}] ${r.differences.first().sql.take(90)}" else "same (${r.statements} statements)"}") }
        File("target").also { it.mkdirs() }.resolve("lethe-synthetic.md").writeText(buildString {
            reports.forEach { r -> appendLine("## ${r.name}: ${if (r.diverges) "DIVERGES" else "same"}"); r.differences.forEach { d -> appendLine("- stmt ${d.index} `${d.sql}` [${d.rule}]\n  - oracle: ${d.oracle}\n  - lethe: ${d.target}") } }
        })
        org.junit.jupiter.api.Assertions.assertEquals(emptyList<String>(), reports.filter { it.diverges && it.name in inScope }.map { it.name }, "in-scope synthetic cases that diverge from Postgres 16")
    }
}
