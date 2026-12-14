// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidates
import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.SqlTarget
import com.sunbeamforce.lethe.testkit.Strictness
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The feature probes (plan M10, E0.2): one small script per feature in `lethe-bench/corpus/probes`, run on real PostgreSQL and on Lethe with strict comparison.
 * The probes are a selection chosen by the maintainers, not a coverage measure. The test writes `target/lethe-probes.json` (the input of `tools/known-gaps.py`, which
 * renders `docs/compat/known-gaps.md`) and fails when the set of probes that differ from PostgreSQL is not exactly the one in `probe-baseline.txt`: a new difference
 * is a regression, and a probe that now matches means the baseline (and the gaps page) must be updated. `-Dlethe.probes.update=true` rewrites the baseline.
 */
class FeatureProbesAgainstLetheTest {
    private val dir = listOf("lethe-bench/corpus", "../lethe-bench/corpus", "corpus").map(::File).first { it.exists() }.resolve("probes")
    /** The differing probes of each profile are a ratchet of their own: `probe-baseline.txt` is PostgreSQL 16's, `probe-baseline-17.txt`, `-18.txt` and `-19.txt` the others'. */
    private val baselineFile = (System.getProperty("lethe.postgres.version")?.substringBefore('.')?.toIntOrNull() ?: 16).let { major ->
        listOf("lethe-conformance/src/test/resources", "src/test/resources").map { File(it, if (major == 16) "probe-baseline.txt" else "probe-baseline-$major.txt") }.first { it.parentFile.exists() }
    }

    private fun json(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "").replace("\t", " ") + "\""

    @Test fun probes() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe")
        val results = dir.listFiles { f -> f.extension == "sql" }!!.sortedBy { it.name }.map { f ->
            val dbs = mutableListOf<BenchDatabase>()
            fun t(c: com.sunbeamforce.lethe.bench.Candidate) = object : SqlTarget {
                var db: BenchDatabase? = null
                override fun connect() = c.createDatabase().also { dbs += it; db = it }.connect()
                override fun connectAs(role: String) = db!!.connectAs(role)
            }
            val text = f.readText()
            val header = Regex("""-- probe: (\S+) / (.*)""").find(text)
            val area = header?.groupValues?.get(1) ?: "other"; val title = header?.groupValues?.get(2) ?: f.nameWithoutExtension
            try {
                val r = Differential.diff(f.nameWithoutExtension, text, t(oracle), t(lethe), Strictness.STRICT)
                Triple(f.nameWithoutExtension, area to title, r)
            } catch (e: Exception) {
                Triple(f.nameWithoutExtension, area to title, com.sunbeamforce.lethe.testkit.CaseReport(f.nameWithoutExtension, 0, listOf(com.sunbeamforce.lethe.testkit.Difference(0, "(harness)", "harness error", "", e.toString().take(200)))))
            } finally { dbs.forEach { runCatching { it.close() } } }
        }
        val differing = results.filter { it.third.diverges }.map { it.first }.sorted()
        println("PROBES ${results.size - differing.size} of ${results.size} probes agree with PostgreSQL under strict comparison")
        File("target").also { it.mkdirs() }.resolve("lethe-probes.json").writeText(buildString {
            append("{\"oracle\":").append(json(System.getProperty("lethe.oracle", "zonky-c"))).append(",\"probes\":[")
            results.forEachIndexed { i, (name, at, r) ->
                if (i > 0) append(",")
                append("{\"name\":").append(json(name)).append(",\"area\":").append(json(at.first)).append(",\"title\":").append(json(at.second)).append(",\"statements\":").append(r.statements)
                append(",\"differences\":[")
                r.differences.forEachIndexed { j, d ->
                    if (j > 0) append(",")
                    append("{\"statement\":").append(d.index).append(",\"sql\":").append(json(d.sql)).append(",\"rule\":").append(json(d.rule)).append(",\"postgresql\":").append(json(d.oracle.take(160))).append(",\"lethe\":").append(json(d.target.take(160))).append("}")
                }
                append("]}")
            }
            append("]}")
        })
        if (System.getProperty("lethe.probes.update") != null) { baselineFile.writeText(differing.joinToString("\n", postfix = "\n")); println("PROBES baseline rewritten: ${differing.size} differing probes"); return }
        if (!baselineFile.exists()) throw AssertionError("no baseline ${baselineFile.name} for this profile: create it with -Dlethe.probes.update=true; the differing probes are ${differing}")
        val expected = baselineFile.readLines().filter { it.isNotBlank() }.sorted()
        assertEquals(expected, differing, "the probes that differ from PostgreSQL changed: a new entry is a regression; a missing entry means a gap closed (update probe-baseline.txt with -Dlethe.probes.update=true and regenerate docs/compat/known-gaps.md with tools/known-gaps.py)")
    }
}
