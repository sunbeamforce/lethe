// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.ParseOutcome
import com.sunbeamforce.lethe.sql.PgQuery
import com.sunbeamforce.lethe.testkit.Differential
import com.sunbeamforce.lethe.testkit.Outcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.io.File
import java.sql.Connection

/**
 * M2.4b evidence sweep (`-Dlethe.evidence.dir=<dir with one folder per project>`). Each directory of migration scripts is one history, run in version order on real
 * Postgres 16 and on Lethe, statement by statement. Only counts and construct labels are written (to `target/migration-evidence.md`), never statement text.
 *
 * A "gap" is a statement the oracle accepts and Lethe rejects; errors that follow an earlier gap and only say that a relation, column or type is missing are cascades and
 * are reported separately. Statements both servers reject (extensions the oracle lacks here, other dialects) are counted but are not Lethe's gaps.
 *
 * "Lethe more lenient" is a statement the oracle rejects and Lethe accepts. After an earlier gap in the same history it is counted apart ("lenient after a gap"): Lethe
 * failed to create what the oracle created, so the oracle's "already exists" and Lethe's success are a cascade, not a difference of behaviour.
 *
 * Repeatability: roles are cluster-wide on the oracle, so every non-system role is dropped after each history (a leftover role made the next run's `CREATE ROLE` fail).
 *
 * Options (`-DargLine="-D...=..."`): `lethe.evidence.dir` (required); `lethe.oracle` (candidate id, default `zonky-c`); `lethe.evidence.show=<text>` prints each gap whose
 * label contains the text, with the start of the statement (an empty value prints all of them); `lethe.evidence.lenient=1` prints each lenient statement.
 */
@EnabledIfSystemProperty(named = "lethe.evidence.dir", matches = ".+")
class MigrationEvidenceTest {
    private class Gap(val project: String, val history: String, val kind: String, val label: String, val cascade: Boolean)
    private class History(val project: String, val dir: String, val files: Int, val statements: Int, val okBoth: Int, val gaps: Int, val cascades: Int, val bothReject: Int, val lenient: Int, val syntaxFailFiles: Int, val placeholderFiles: Int)

    private fun versionKey(name: String): List<Long> {
        val m = Regex("""^[VvRrUu]?(\d+(?:[._]\d+)*)""").find(name)
        val nums = (m?.groupValues?.get(1) ?: name).split('.', '_').mapNotNull { it.toLongOrNull() }
        return nums.ifEmpty { listOf(Long.MAX_VALUE) }
    }
    private val versionOrder = Comparator<File> { a, b ->
        val ka = versionKey(a.name); val kb = versionKey(b.name)
        for (i in 0 until maxOf(ka.size, kb.size)) { val c = (ka.getOrNull(i) ?: -1).compareTo(kb.getOrNull(i) ?: -1); if (c != 0) return@Comparator c }
        a.name.compareTo(b.name)
    }

    /** Statements of one file: the real parser's own boundaries when the file parses, otherwise the quote-aware splitter. */
    private fun statementsOf(text: String): Pair<List<String>, Boolean> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val r = PgQuery.parse(text)
        if (r is ParseOutcome.Ok) {
            val stmts = r.value["stmts"]?.items ?: emptyList()
            return stmts.map { s ->
                val loc = (s["stmt_location"] as? Json.Num)?.int ?: 0; val len = (s["stmt_len"] as? Json.Num)?.int ?: 0
                String(bytes, loc, if (len == 0) bytes.size - loc else len, Charsets.UTF_8).trim()
            }.filter { it.isNotEmpty() } to false
        }
        return Differential.split(text) to true
    }

    private fun kindOf(sql: String): String = (PgQuery.parse(sql) as? ParseOutcome.Ok)?.value?.get("stmts")?.get(0)?.get("stmt")?.let { (it as? Json.Obj)?.fields?.keys?.firstOrNull() } ?: "(syntax error)"

    /** What the statement is about, from the parse tree: extension names, ALTER subtypes, index methods, function languages and so on. */
    private fun features(sql: String): List<String> {
        val stmt = (PgQuery.parse(sql) as? ParseOutcome.Ok)?.value?.get("stmts")?.get(0)?.get("stmt") as? Json.Obj ?: return emptyList()
        val (k, v) = stmt.fields.entries.first()
        val out = ArrayList<String>()
        when (k) {
            "CreateExtensionStmt" -> out += "extension ${v["extname"]?.str}"
            "AlterTableStmt" -> v["cmds"]?.items?.forEach { c -> out += "alter table ${c["AlterTableCmd"]?.get("subtype")?.str}" }
            "IndexStmt" -> { out += "index method ${v["accessMethod"]?.str}"; if (v["whereClause"] != null) out += "partial index"; if (v["concurrent"] != null) out += "index concurrently"; if (v["indexParams"]?.items?.any { it["IndexElem"]?.get("expr") != null } == true) out += "expression index" }
            "CreateFunctionStmt" -> out += "function language " + (v["options"]?.items?.firstNotNullOfOrNull { o -> o["DefElem"]?.takeIf { it["defname"]?.str == "language" }?.get("arg")?.get("String")?.get("sval")?.str } ?: "?")
            "DefineStmt" -> out += "define ${v["kind"]?.str}"
            "CreateStmt" -> { if (v["partspec"] != null) out += "partitioned table"; if (v["inhRelations"] != null) out += "inherits"; if (v["relation"]?.get("relpersistence")?.str == "t") out += "temporary table"; if (v["relation"]?.get("relpersistence")?.str == "u") out += "unlogged table" }
            "CreateTableAsStmt" -> out += "create table as ${v["objtype"]?.str}"
            "CommentStmt" -> out += "comment on ${v["objtype"]?.str}"
            "GrantStmt" -> out += "grant ${v["objtype"]?.str}"
            "CreateTrigStmt" -> out += "trigger"
            "ViewStmt" -> out += "view"
        }
        return out
    }

    /** A short, name-level description of why Lethe rejected something, stable enough to count. */
    private fun labelOf(e: Outcome.Error): String {
        val m = e.message.removePrefix("ERROR: ")
        Regex("""^(.*) is not supported yet""").find(m)?.let { return it.groupValues[1].take(80) }
        Regex("""function ([\w.]+)\(.*\) does not exist""").find(m)?.let { return "function ${it.groupValues[1]}()" }
        Regex("""type "([^"]+)" does not exist""").find(m)?.let { return "type ${it.groupValues[1]}" }
        return (e.sqlState ?: "?") + " " + m.replace(Regex("\"[^\"]*\""), "\"_\"").replace(Regex("\\d+"), "N").take(70)
    }

    private fun isCascade(e: Outcome.Error) = e.sqlState in setOf("42P01", "42703", "42P07", "42701", "42710", "42P16", "42704") &&
        !Regex("""type "[^"]+" does not exist""").containsMatchIn(e.message) || Regex("""relation "[^"]+" does not exist|column "[^"]+" (of relation "[^"]+" )?does not exist""").containsMatchIn(e.message)

    private fun run(conn: Connection, sql: String) = Differential.run(conn, sql)

    /** Roles belong to the whole oracle cluster, not to one database: drop every role a history created so the next history (and the next run) starts clean. */
    private fun dropOracleRoles(oracle: Candidate) {
        oracle.createDatabase().use { admin ->
            admin.connect().use { c ->
                val roles = c.createStatement().use { st -> st.executeQuery("select rolname from pg_roles where rolname !~ '^pg_' and rolname <> current_user").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
                for (r in roles) c.createStatement().use { st ->
                    val q = "\"" + r.replace("\"", "\"\"") + "\""
                    runCatching { st.execute("drop owned by $q") }; runCatching { st.execute("drop role $q") }
                }
            }
        }
    }

    @Test fun sweep() {
        val root = File(System.getProperty("lethe.evidence.dir"))
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe = Candidates.byId("lethe").also { it.start() }
        val histories = ArrayList<History>(); val gaps = ArrayList<Gap>()
        val kinds = HashMap<String, Int>(); val kindFail = HashMap<String, Int>(); val featureCount = HashMap<String, Int>(); val featureProjects = HashMap<String, MutableSet<String>>()
        val bothRejectLabels = HashMap<String, Int>(); val lenientLabels = HashMap<String, Int>()
        for (projDir in root.listFiles { f -> f.isDirectory }!!.sortedBy { it.name }) {
            val groups = projDir.walkTopDown().filter { it.isFile && it.extension.equals("sql", true) }.groupBy { it.parentFile.path }
            for ((dir, files) in groups.toSortedMap()) {
                val ordered = files.sortedWith(versionOrder)
                var placeholders = 0; var syntaxFail = 0
                val stmts = ArrayList<String>()
                for (f in ordered) {
                    var text = f.readText()
                    if (Regex("""\$\{[^}]*}""").containsMatchIn(text)) { placeholders++; text = text.replace(Regex("""\$\{[^}]*}"""), "public") }
                    val (ss, failed) = statementsOf(text); if (failed) syntaxFail++
                    stmts += ss
                }
                if (stmts.isEmpty()) continue
                val capped = stmts.take(15_000)
                val oDb = oracle.createDatabase(); val lDb = lethe.createDatabase()
                val hKinds = HashMap<String, Int>(); val hKindFail = HashMap<String, Int>(); val hFeatures = HashMap<String, Int>(); val hBoth = HashMap<String, Int>(); val hLenient = HashMap<String, Int>(); val hGaps = ArrayList<Gap>()
                var ok = 0; var gapN = 0; var cascades = 0; var both = 0; var len = 0; var lenAfterGap = 0; var sawGap = false
                try {
                    oDb.connect().use { oc -> lDb.connect().use { lc ->
                        for (c in listOf(oc, lc)) c.createStatement().use { it.execute("set statement_timeout = '20s'") }
                        for (s in capped) {
                            val kind = kindOf(s)
                            hKinds.merge(kind, 1, Int::plus)
                            features(s).forEach { f -> hFeatures.merge(f, 1, Int::plus) }
                            val o = run(oc, s); val l = run(lc, s)
                            when {
                                o is Outcome.Error && l is Outcome.Error -> { both++; hBoth.merge("${o.sqlState} ${o.message.removePrefix("ERROR: ").replace(Regex("\"[^\"]*\""), "\"_\"").take(60)}", 1, Int::plus) }
                                o !is Outcome.Error && l is Outcome.Error -> {
                                    val cascade = sawGap && isCascade(l)
                                    if (cascade) cascades++ else { gapN++; sawGap = true }
                                    System.getProperty("lethe.evidence.show")?.let { w -> if (labelOf(l).contains(w)) println("EVIDENCE-DETAIL ${labelOf(l)} | $kind | ${s.replace(Regex("\\s+"), " ").take(170)}") }
                                    hKindFail.merge(kind, 1, Int::plus)
                                    hGaps += Gap(projDir.name, dir, kind, labelOf(l), cascade)
                                }
                                o is Outcome.Error && l !is Outcome.Error && sawGap -> lenAfterGap++
                                o is Outcome.Error && l !is Outcome.Error -> { len++; if (System.getProperty("lethe.evidence.lenient") != null) println("EVIDENCE-LENIENT ${projDir.name} | $kind | oracle: ${o.sqlState} ${o.message.take(120)} | ${s.replace(Regex("\\s+"), " ").take(200)}"); hLenient.merge("${o.sqlState} ${o.message.removePrefix("ERROR: ").replace(Regex("\"[^\"]*\""), "\"_\"").take(60)}", 1, Int::plus) }
                                else -> ok++
                            }
                        }
                    } }
                } finally { runCatching { oDb.close() }; runCatching { lDb.close() }; runCatching { dropOracleRoles(oracle) } }
                // a history that real Postgres mostly rejects is written for another dialect: it is listed but does not count towards the rankings
                val dialect = (ok + gapN + cascades + len) < 0.4 * capped.size
                if (!dialect) {
                    gaps += hGaps; hKinds.forEach { (k, v) -> kinds.merge(k, v, Int::plus) }; hKindFail.forEach { (k, v) -> kindFail.merge(k, v, Int::plus) }
                    hFeatures.forEach { (k, v) -> featureCount.merge(k, v, Int::plus); featureProjects.getOrPut(k) { HashSet() } += projDir.name }
                    hBoth.forEach { (k, v) -> bothRejectLabels.merge(k, v, Int::plus) }; hLenient.forEach { (k, v) -> lenientLabels.merge(k, v, Int::plus) }
                }
                histories += History(projDir.name, dir.removePrefix(projDir.path) + if (dialect) " (other dialect, skipped)" else "", ordered.size, capped.size, ok, gapN, cascades, both, len, syntaxFail, placeholders)
                println("EVIDENCE ${projDir.name}${dir.removePrefix(projDir.path)}: ${ordered.size} files, ${capped.size} statements, ok=$ok gaps=$gapN cascades=$cascades bothReject=$both lethe-lenient=$len lenient-after-gap=$lenAfterGap")
            }
        }
        val real = gaps.filter { !it.cascade }
        val byLabel = real.groupBy { it.label }.map { (l, g) -> Triple(l, g.map { it.project }.toSet().size, g.size) }.sortedWith(compareByDescending<Triple<String, Int, Int>> { it.second }.thenByDescending { it.third })
        val sb = StringBuilder()
        sb.appendLine("# Migration evidence (generated by MigrationEvidenceTest; counts and labels only)\n")
        val pg = histories.filter { !it.dir.endsWith("skipped)") }
        sb.appendLine("Histories: ${pg.size} Postgres-dialect histories in ${pg.map { it.project }.toSet().size} projects (${histories.size - pg.size} other-dialect histories skipped); statements ${pg.sumOf { it.statements }}; both accept ${pg.sumOf { it.okBoth }}; Lethe gaps ${pg.sumOf { it.gaps }} (+ ${pg.sumOf { it.cascades }} cascades); both reject ${pg.sumOf { it.bothReject }}; Lethe more lenient ${pg.sumOf { it.lenient }}.\n")
        sb.appendLine("## Per history\n\n| project | history | files | statements | both ok | gaps | cascades | both reject | placeholders | syntax-failed files |\n|---|---|---|---|---|---|---|---|---|---|")
        histories.forEach { sb.appendLine("| ${it.project} | ${it.dir.takeLast(90)} | ${it.files} | ${it.statements} | ${it.okBoth} | ${it.gaps} | ${it.cascades} | ${it.bothReject} | ${it.placeholderFiles} | ${it.syntaxFailFiles} |") }
        sb.appendLine("\n## Gaps ranked by the number of projects they hit\n\n| gap | projects | statements |\n|---|---|---|")
        byLabel.take(80).forEach { sb.appendLine("| ${it.first} | ${it.second} | ${it.third} |") }
        sb.appendLine("\n## Statement kinds (all statements) and how many of them Lethe failed\n\n| kind | statements | Lethe gaps and cascades |\n|---|---|---|")
        kinds.entries.sortedByDescending { it.value }.forEach { sb.appendLine("| ${it.key} | ${it.value} | ${kindFail[it.key] ?: 0} |") }
        sb.appendLine("\n## Constructs seen (statements, projects)\n\n| construct | statements | projects |\n|---|---|---|")
        featureCount.entries.sortedByDescending { featureProjects[it.key]!!.size * 100000 + it.value }.take(80).forEach { sb.appendLine("| ${it.key} | ${it.value} | ${featureProjects[it.key]!!.size} |") }
        sb.appendLine("\n## Statements both servers rejected (labels)\n\n| error | statements |\n|---|---|")
        bothRejectLabels.entries.sortedByDescending { it.value }.take(25).forEach { sb.appendLine("| ${it.key} | ${it.value} |") }
        sb.appendLine("\n## Statements only Lethe accepted (labels)\n\n| oracle error | statements |\n|---|---|")
        lenientLabels.entries.sortedByDescending { it.value }.take(15).forEach { sb.appendLine("| ${it.key} | ${it.value} |") }
        File("target").mkdirs(); File("target/migration-evidence.md").writeText(sb.toString())
        println("EVIDENCE written target/migration-evidence.md")
    }
}
