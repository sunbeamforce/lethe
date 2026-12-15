// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.ParseOutcome
import com.sunbeamforce.lethe.sql.PgQuery

/** What a procedure with OUT or INOUT parameters hands back to CALL: the values of those parameters when it ended. */
internal class ProcedureOut(val values: List<Any?>)

/** Runs user-defined functions: PL/pgSQL by walking the parse tree libpg_query produces, SQL functions by executing their statements. */
internal class PlInterpreter(private val s: EngineSession) {
    private sealed class Ctl {
        object Next : Ctl()
        class Exit(val label: String?) : Ctl()
        class Cont(val label: String?) : Ctl()
        class Ret(val value: Any?) : Ctl()
    }

    private fun unsupported(what: String): Nothing = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not supported yet in PL/pgSQL")

    // ---- parsing ---------------------------------------------------------------------------------------------------------------------

    private fun render(t: PgType) = TypeSupport.display(t)

    /** The CREATE FUNCTION text libpg_query's PL/pgSQL parser wants: only the signature (for the variables) and the body matter. */
    /** Variables declared with a composite type (a `CREATE TYPE ... AS` type, or `table%rowtype`) become `record` for the parser, which cannot see types; their declared type is kept. */
    private fun rewriteComposites(body: String): Pair<String, Map<String, RecordType>> {
        val found = LinkedHashMap<String, RecordType>()
        val re = Regex("""(?im)(^|;|\bdeclare\b)(\s*)([a-z_][a-z0-9_]*)(\s+)([a-z_][a-z0-9_.]*)(%rowtype)?(?=\s*(?:;|:=|=|\bdefault\b))""")
        val out = re.replace(body) { m ->
            val type = compositeNamed(m.groupValues[5], m.groupValues[6].isNotEmpty()) ?: return@replace m.value
            found[m.groupValues[3].lowercase()] = type
            m.groupValues[1] + m.groupValues[2] + m.groupValues[3] + m.groupValues[4] + "record"
        }
        return out to found
    }

    /** The composite type a declaration names: a created composite type, or the row type of a table or view. */
    private fun compositeNamed(name: String, rowtype: Boolean): RecordType? {
        val parts = name.split('.')
        val schema = if (parts.size == 2) parts[0] else null
        val n = parts.last()
        if (!rowtype) (if (schema != null) s.db.compositeIn(schema, n) else s.db.compositeType(n))?.let { return it }
        val rel = try { s.relationOf(com.sunbeamforce.lethe.sql.QName(schema, n)) } catch (e: PgException) { return null }
        return when (rel) {
            is Table -> RecordType(rel.columns.map { it.name to it.type }, rel.name)
            is View -> RecordType(rel.columns.map { it.name to it.type }, rel.name)
            else -> null
        }
    }

    private fun synthetic(fn: UserFunction, body0: String = fn.body): String {
        val ins = fn.params.filter { it.mode != "TABLE" }
        // libpg_query's PL/pgSQL parser only accepts a refcursor variable that was declared in the body, so a refcursor parameter is renamed here and re-declared (see newFrame)
        val sig = ins.withIndex().joinToString(", ") { (i, p) -> (if (p.mode == "IN") "" else p.mode.lowercase() + " ") + (if ((p.type === Refcursor || (p.type is RecordType && (p.type as RecordType).typeName != null)) && p.name != null) "\"lethe_arg$i\" text" else (p.name?.let { n -> "\"" + n.replace("\"", "\"\"") + "\" " } ?: "") + render(p.type)) }
        val refcursors = ins.filter { (it.type === Refcursor || (it.type is RecordType && (it.type as RecordType).typeName != null)) && it.name != null }
        val body = if (refcursors.isEmpty()) body0 else "declare " + refcursors.joinToString(" ") { "\"" + it.name!!.replace("\"", "\"\"") + "\" " + (if (it.type === Refcursor) "refcursor" else "record") + ";" } + " begin " + body0.trimEnd().trimEnd(';') + "; end"
        val outParams = fn.params.filter { it.mode == "OUT" || it.mode == "INOUT" }
        val ret = when (fn.returnKind) {
            // 18 and later compile that a function with OUT parameters returns their type; a procedure's result is its OUT values
            ReturnKind.VOID -> if (fn.procedure && outParams.isNotEmpty() && s.engine.version.major >= 18) (if (outParams.size == 1) render(outParams[0].type) else "record") else "void"
            ReturnKind.TRIGGER -> "trigger"
            ReturnKind.SCALAR -> render(fn.returnType!!); ReturnKind.SET_SCALAR -> "setof " + render(fn.returnType!!)
            ReturnKind.SET_ROWS -> if (fn.params.any { it.mode == "TABLE" }) "table(" + fn.params.filter { it.mode == "TABLE" }.joinToString(", ") { "\"" + (it.name ?: "column") + "\" " + render(it.type) } + ")" else "setof record"
        }
        return "create function lethe_fn($sig) returns $ret language plpgsql as \$lethe\$$body\$lethe\$"
    }

    /** `declare r x%type` where `x` is a parameter: the declared type of that parameter (for a polymorphic one, the pseudo type: the value keeps the type it has). */
    private fun percentTypeOfParameter(fn: UserFunction, typname: String?): PgType? {
        val name = typname?.let { Regex("(?i)^([a-z_][a-z0-9_]*)%type$").matchEntire(it.trim())?.groupValues?.get(1) } ?: return null
        return fn.params.firstOrNull { it.name.equals(name, ignoreCase = true) }?.type
    }

    /** PostgreSQL 18 and later name a variable's type as the catalog does (`_int4`, `bool`), earlier majors as it was written (`int[]`); an array's catalog name is `_` and its element's. */
    private fun typeOf(typname: String): PgType? {
        val name = typname.trim()
        val array = name.length > 1 && name[0] == '_' && !name.contains('.') && !name.contains('"')
        fun resolve(n: String) = try { s.resolveTypeName(n) } catch (e: PgException) { if (array) null else throw e } catch (e: Exception) { null }
        // a type whose own name begins with an underscore is tried as written before it is read as an array's catalog name
        return if (array) resolve(name) ?: try { s.resolveTypeName(name.substring(1) + "[]") } catch (e: PgException) { throw e } catch (e: Exception) { null }
        else resolve(name)
    }

    fun program(fn: UserFunction): PlProgram {
        fn.program?.let { return it }
        val (body, composites) = rewriteComposites(fn.body)
        val text = synthetic(fn, body)
        val json = when (val r = try { PgQuery.parsePlpgsql(text, s.engine.version.parserMajor) } catch (e: com.sunbeamforce.lethe.sql.ParserResourceException) {
            throw when (e.kind) { com.sunbeamforce.lethe.sql.ParserResourceException.Kind.INTERRUPTED -> PgException("57014", "canceling statement due to user request"); com.sunbeamforce.lethe.sql.ParserResourceException.Kind.STACK_DEPTH -> PgException("54001", "stack depth limit exceeded"); else -> PgException("53200", e.message ?: "the SQL parser ran out of resources") } }) {
            is ParseOutcome.Ok -> r.value
            is ParseOutcome.Failure -> throw PgException(SqlState.SYNTAX_ERROR, r.failure.message).also { it.position = null }
        }
        val f = json[0]!!["PLpgSQL_function"]!!
        val datums = f["datums"]!!.items.map { d ->
            val (k, v) = (d as Json.Obj).fields.entries.first()
            when (k) {
                "PLpgSQL_var" -> PlDatum(PlDatum.Kind.VAR, if (v["promise"] != null) null else v["refname"]?.str,
                    // 18 and later compile a polymorphic function for a concrete type of their own choosing; its parameters keep the declared (polymorphic) type
                    (if (fn.polymorphic) fn.params.firstOrNull { p -> p.name != null && p.name == v["refname"]?.str }?.type else null)
                        ?: percentTypeOfParameter(fn, v["datatype"]?.get("PLpgSQL_type")?.get("typname")?.str) ?: typeOf(v["datatype"]?.get("PLpgSQL_type")?.get("typname")?.str ?: "text") ?: Text, (v["lineno"] as? Json.Num)?.int ?: 0,
                    v["default_val"]?.get("PLpgSQL_expr")?.get("query")?.str, v["isconst"]?.let { it is Json.Bool && it.value } ?: false, -1, null, emptyList(),
                    v["cursor_explicit_expr"]?.get("PLpgSQL_expr")?.get("query")?.str, (v["cursor_explicit_argrow"] as? Json.Num)?.int ?: -1, (v["cursor_options"] as? Json.Num)?.int ?: 0)
                "PLpgSQL_rec" -> PlDatum(PlDatum.Kind.REC, v["refname"]?.str, v["refname"]?.str?.let { composites[it.lowercase()] } ?: fn.params.firstOrNull { p -> p.name == v["refname"]?.str }?.type as? RecordType, (v["lineno"] as? Json.Num)?.int ?: 0, null, false, -1, null, emptyList())
                "PLpgSQL_row" -> PlDatum(PlDatum.Kind.ROW, v["refname"]?.str, null, (v["lineno"] as? Json.Num)?.int ?: 0, null, false, -1, null, v["fields"]?.items?.map { it["name"]!!.str!! to ((it["varno"] as? Json.Num)?.int ?: 0) } ?: emptyList())
                "PLpgSQL_recfield" -> PlDatum(PlDatum.Kind.RECFIELD, null, null, 0, null, false, ((v["recparentno"] as? Json.Num)?.int ?: 0), v["fieldname"]?.str, emptyList())
                else -> unsupported("datum $k")
            }
        }
        return PlProgram(datums, f["action"]!!["PLpgSQL_stmt_block"]!!, (f["new_varno"] as? Json.Num)?.int ?: (if (f["old_varno"] != null) 0 else -1), (f["old_varno"] as? Json.Num)?.int ?: -1).also { it.composites = composites; fn.program = it }
    }

    // ---- calling -----------------------------------------------------------------------------------------------------------------------

    private fun newFrame(fn: UserFunction, prog: PlProgram, args: List<Any?>): PlFrame {
        val f = PlFrame(fn, prog)
        // the arguments are the first variables, in declaration order (inputs, outputs and TABLE columns alike)
        var ai = 0
        for ((i, p) in fn.params.withIndex()) if (i < prog.datums.size) { if (p.mode == "IN" || p.mode == "INOUT" || p.mode == "VARIADIC") f.values[i] = args.getOrNull(ai++) }
        val foundIdx = prog.datums.indexOfFirst { it.name == "found" && it.kind == PlDatum.Kind.VAR }
        if (foundIdx >= 0) f.values[foundIdx] = false
        for ((i, p) in fn.params.withIndex()) if (p.type is RecordType && (p.type as RecordType).typeName != null && p.name != null && i < prog.datums.size && p.mode != "TABLE") {
            val local = prog.datums.indexOfFirst { it.name == p.name && it.kind == PlDatum.Kind.REC }
            if (local >= 0) f.values[local] = toPlRecord(f.values[i], null, p.type as RecordType)
        }
        for ((i, p) in fn.params.withIndex()) if (p.type === Refcursor && p.name != null && i < prog.datums.size && p.mode != "TABLE") {
            val local = prog.datums.indexOfFirst { it.name == p.name && it.kind == PlDatum.Kind.VAR && it.type === Refcursor }
            if (local >= 0) f.values[local] = f.values[i]          // the declared copy of a refcursor parameter starts with the argument
        }
        return f
    }

    private inline fun <T> withFrame(f: PlFrame, body: () -> T): T {
        s.plFrames.addLast(f)
        try { return body() } finally { s.plFrames.removeLast() }
    }

    /** The parameter that is the result of a function with a single OUT or INOUT parameter (its value is returned when the body ends or says `RETURN;`), or -1. */
    private fun outSlot(fn: UserFunction): Int {
        if (fn.returnKind != ReturnKind.SCALAR) return -1
        val outs = fn.params.withIndex().filter { it.value.mode == "OUT" || it.value.mode == "INOUT" }
        return if (outs.size == 1) outs[0].index else -1
    }

    /** Runs a scalar or void function and returns its value. */
    fun call(fn: UserFunction, args: List<Any?>, atomic: Boolean = !fn.procedure): Any? {
        if (fn.strict && args.any { it == null }) return null
        return when (fn.language) {
            "plpgsql" -> {
                val prog = program(fn); val f = newFrame(fn, prog, args)
                val savedControl = s.txControlOk; if (atomic) s.txControlOk = false          // a function (unlike a procedure or a DO block) cannot end the transaction
                try { withFrame(f) {
                    initDefaults(f, fn.params.size)
                    when (val c = execBlock(f, prog.action, true)) {
                        is Ctl.Ret -> c.value
                        else -> if (fn.returnKind == ReturnKind.VOID || fn.procedure) Unit else if (outSlot(fn) >= 0) f.values[outSlot(fn)] else throw PgException("2F005", "control reached end of function without RETURN")
                    }.let { if (fn.returnKind == ReturnKind.VOID) Unit else recordResult(fn, it) }
                        .let { r -> if (fn.procedure) fn.params.indices.filter { fn.params[it].mode == "OUT" || fn.params[it].mode == "INOUT" }.takeIf { it.isNotEmpty() }?.let { idx -> ProcedureOut(idx.map { f.values[it] }) } ?: r else r }
                } } finally { s.txControlOk = savedControl }
            }
            "sql" -> callSql(fn, args).let { rows -> if (fn.returnKind == ReturnKind.VOID) Unit else if (fn.returnType is RecordType) rows.firstOrNull()?.let { r -> recordResult(fn, r.toList()) } else rows.firstOrNull()?.firstOrNull() }
            else -> unsupported("language ${fn.language}")
        }
    }

    /** A composite function result as a list of field values (a PL record, or a row of the right shape). */
    private fun recordResult(fn: UserFunction, v: Any?): Any? {
        val rt = fn.returnType as? RecordType ?: return v
        val values: List<Any?> = when (v) { null -> return null; is PlRecord -> v.values.toList(); is List<*> -> v; else -> return v }
        if (values.size != rt.fields.size) throw PgException(SqlState.DATATYPE_MISMATCH, "returned record type does not match expected record type").withDetail("Number of returned columns (${values.size}) does not match expected column count (${rt.fields.size}).")
        val src: List<PgType>? = (v as? PlRecord)?.columns?.map { it.second }
        return values.mapIndexed { i, x -> if (x == null || src == null || src[i].oid == rt.fields[i].second.oid) x else BCast.convert(x, src[i], rt.fields[i].second, true, s.session) }
    }

    /** Runs a trigger function for one event; returns the row it returned (a [PlRecord]) or null. */
    fun callTrigger(def: TriggerDef, op: String, old: Array<Any?>?, new: Array<Any?>?): PlRecord? {
        val fn = def.function
        val prog = program(fn); val f = PlFrame(fn, prog)
        f.trigger = TriggerInfo(def, op)
        val cols = def.table.columns.map { it.name to it.type }
        // the side an operation does not have (OLD for INSERT, NEW for DELETE) is a row of NULLs of the table's type, so `old.id` has its type
        val absent = { PlRecord(cols, arrayOfNulls(cols.size)) }
        if (prog.newSlot >= 0) f.values[prog.newSlot] = new?.let { PlRecord(cols, it.copyOf()) } ?: if (def.forEachRow) absent() else null
        if (prog.oldSlot >= 0) f.values[prog.oldSlot] = old?.let { PlRecord(cols, it.copyOf()) } ?: if (def.forEachRow) absent() else null
        val foundIdx = prog.datums.indexOfFirst { it.name == "found" && it.kind == PlDatum.Kind.VAR }
        if (foundIdx >= 0) f.values[foundIdx] = false
        val savedControl = s.txControlOk; s.txControlOk = false
        try { return withFrame(f) {
            initDefaults(f, 0)
            when (val c = execBlock(f, prog.action, true)) {
                is Ctl.Ret -> c.value as? PlRecord
                else -> throw PgException("2F005", "control reached end of trigger procedure without RETURN")
            }
        } } finally { s.txControlOk = savedControl }
    }

    /** Runs a set-returning function and returns its rows. */
    fun callSet(fn: UserFunction, args: List<Any?>): List<Array<Any?>> {
        if (fn.strict && args.any { it == null }) return emptyList()
        return when (fn.language) {
            "plpgsql" -> {
                val prog = program(fn); val f = newFrame(fn, prog, args)
                val savedControl = s.txControlOk; s.txControlOk = false
                try { withFrame(f) { initDefaults(f, fn.params.size); execBlock(f, prog.action, true); f.resultRows } } finally { s.txControlOk = savedControl }
            }
            "sql" -> callSql(fn, args).map { r -> r }
            else -> unsupported("language ${fn.language}")
        }
    }

    /** The statements compiled so far for [prog], by this session: a compiled statement is bound to the session that made it (its settings, current role, temporary tables), so sessions never share them. */
    private val planCaches = java.util.IdentityHashMap<PlProgram, HashMap<String, Prepared>>()
    private fun plans(prog: PlProgram): HashMap<String, Prepared> = planCaches.getOrPut(prog) { HashMap() }

    /** The statements of an SQL function, run in order; the rows of the last one are the function's result. */
    private fun callSql(fn: UserFunction, args: List<Any?>): List<Array<Any?>> {
        val prog = sqlProgram(fn)
        val f = newFrame(fn, prog, args)
        for ((i, a) in args.withIndex()) if (i < f.values.size) f.values[i] = a
        return withFrame(f) {
            var last: List<Array<Any?>> = emptyList()
            for ((i, stmt) in (fn.sqlBody ?: s.parseSql(fn.body)).withIndex()) {
                val key = "sql:$i"
                val cached = plans(prog)[key]
                val p = if (cached != null && (cached.generation < 0 || cached.generation == s.db.schemaGeneration.get())) cached
                        else s.withPlScope(PlScope(f, 0, fn.name)) { s.prepareStatement(stmt, fn.body, fn.inputParams.map { it.type }) }.also { plans(prog)[key] = it }
                val r = s.plRun(p, args)
                last = (r as? Result.Rows)?.rows ?: emptyList()
            }
            last
        }
    }

    /**
     * What `CREATE FUNCTION` and `CREATE PROCEDURE` check in a `LANGUAGE sql` body: every statement is analysed with the declared parameters (so a missing table, column, function or sequence
     * fails now), `$n` beyond the declared parameters is refused, and the last statement has to give the declared result (42P13).
     */
    fun checkSqlBody(fn: UserFunction) {
        val ins = fn.inputParams
        val n = ins.size
        val prog = sqlProgram(fn)
        val f = newFrame(fn, prog, List(n) { null })
        withFrame(f) {
            var last: Prepared? = null
            for (stmt in fn.sqlBody ?: s.parseSql(fn.body)) {
                last = s.withPlScope(PlScope(f, 0, fn.name)) { s.prepareStatement(stmt, fn.body, ins.map { it.type }, strictSequences = true) }
                if (last.paramTypes.size > n) throw PgException("42P02", "there is no parameter " + "$" + (n + 1))
            }
            if (!fn.procedure && fn.returnKind != ReturnKind.VOID && fn.returnKind != ReturnKind.TRIGGER) checkSqlResult(fn, last)
        }
    }

    private fun checkSqlResult(fn: UserFunction, last: Prepared?) {
        val what = when (fn.returnKind) { ReturnKind.SET_ROWS -> "record"; else -> fn.returnType?.let { TypeSupport.display(it) } ?: "record" }
        fun mismatch(detail: String): Nothing = throw PgException("42P13", "return type mismatch in function declared to return " + what).also { it.detail = detail }
        val cols = last?.columns?.takeIf { it.isNotEmpty() } ?: mismatch("Function's final statement must be SELECT or INSERT/UPDATE/DELETE RETURNING.")
        val wanted: List<PgType> = when (fn.returnKind) {
            ReturnKind.SET_ROWS -> fn.columns.map { it.second }
            else -> listOfNotNull(fn.returnType?.takeIf { it !is RecordType })
        }
        if (wanted.isEmpty()) return
        if (cols.size > wanted.size) mismatch("Final statement returns too many columns.")
        if (cols.size < wanted.size) mismatch("Final statement returns too few columns.")
        val a = Analyzer(s.session)
        for ((i, c) in cols.withIndex()) {
            try { a.coerce(BColumn(0, c.type, "result"), wanted[i], assignment = true) }
            catch (e: PgException) { mismatch("Final statement returns " + TypeSupport.display(c.type) + " instead of " + TypeSupport.display(wanted[i]) + " at column " + (i + 1) + ".") }
        }
    }

    private fun sqlProgram(fn: UserFunction): PlProgram = fn.program ?: PlProgram(fn.params.map { p -> PlDatum(PlDatum.Kind.VAR, p.name, p.type, 0, null, false, -1, null, emptyList()) }, Json.Null).also { fn.program = it }

    /** Runs the body of `DO` once. */
    fun runDo(body: String) {
        val fn = UserFunction("public", "lethe_do", emptyList(), ReturnKind.VOID, null, emptyList(), "plpgsql", body, false, "volatile", false)
        call(fn, emptyList(), atomic = false)
    }

    private fun initDefaults(f: PlFrame, from: Int) {
        for (i in from until f.program.datums.size) {
            val d = f.program.datums[i]
            if (d.kind == PlDatum.Kind.VAR && d.defaultExpr != null) evalSqlTyped(f, "select " + d.defaultExpr, d.lineno).let { (v, t) -> assignVar(f, i, v, t) }
        }
    }

    // ---- blocks and statements -----------------------------------------------------------------------------------------------------------

    private fun execBody(f: PlFrame, stmts: List<Json>?): Ctl {
        if (stmts != null) for (st in stmts) { val c = execStmt(f, st); if (c !== Ctl.Next) return c }
        return Ctl.Next
    }

    private fun execBlock(f: PlFrame, blk: Json, top: Boolean): Ctl {
        val label = blk["label"]?.str
        if (!top) reinitBlockVariables(f, blk)
        val handlers = blk["exceptions"]?.get("PLpgSQL_exception_block")?.get("exc_list")?.items
        val c: Ctl = if (handlers == null) execBody(f, blk["body"]?.items) else {
            try { s.subtransaction { execBody(f, blk["body"]?.items) } }
            catch (e: PgException) {
                val h = handlers.firstOrNull { x -> x["PLpgSQL_exception"]!!["conditions"]!!.items.any { c -> PlConditions.matches(c["PLpgSQL_condition"]!!["condname"]!!.str!!, e.sqlState) } } ?: throw e
                setSqlState(f, e)
                val saved = f.currentException; f.currentException = e
                try { execBody(f, h["PLpgSQL_exception"]!!["action"]?.items) } finally { f.currentException = saved }
            }
        }
        return if ((c is Ctl.Exit && c.label != null && c.label == label) || (c is Ctl.Cont && c.label != null && c.label == label)) Ctl.Next else c
    }

    /** A nested block that declares variables sets them to their defaults each time it is entered (found by line numbers: the declarations precede the block's BEGIN). */
    private fun reinitBlockVariables(f: PlFrame, blk: Json) {
        val line = (blk["lineno"] as? Json.Num)?.int ?: return
        for ((i, d) in f.program.datums.withIndex()) if (d.kind == PlDatum.Kind.VAR && d.lineno in 1 until line && d.defaultExpr != null && i >= (f.fn?.params?.size ?: 0) && declaredDirectlyBefore(f, d, line)) evalSqlTyped(f, "select " + d.defaultExpr, d.lineno).let { (v, t) -> assignVar(f, i, v, t) }
    }

    private fun declaredDirectlyBefore(f: PlFrame, d: PlDatum, blockLine: Int): Boolean = d.lineno == blockLine - 1 || d.lineno == blockLine

    private fun setSqlState(f: PlFrame, e: PgException) {
        val st = f.program.datums.indexOfLast { it.name == "sqlstate" }; val em = f.program.datums.indexOfLast { it.name == "sqlerrm" }
        if (st >= 0) f.values[st] = e.sqlState; if (em >= 0) f.values[em] = e.message ?: ""
    }

    private fun execStmt(f: PlFrame, node: Json): Ctl {
        val (k, v) = (node as Json.Obj).fields.entries.first()
        val line = (v["lineno"] as? Json.Num)?.int ?: 0
        s.checkCancel()
        return when (k) {
            "PLpgSQL_stmt_block" -> execBlock(f, v, false)
            "PLpgSQL_stmt_assign" -> { assign(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_if" -> {
                if (cond(f, v["cond"]!!, line)) execBody(f, v["then_body"]?.items)
                else {
                    val el = v["elsif_list"]?.items?.firstOrNull { cond(f, it["PLpgSQL_if_elsif"]!!["cond"]!!, line) }
                    if (el != null) execBody(f, el["PLpgSQL_if_elsif"]!!["stmts"]?.items) else execBody(f, v["else_body"]?.items)
                }
            }
            "PLpgSQL_stmt_case" -> execCase(f, v, line)
            "PLpgSQL_stmt_loop" -> loop(f, v["label"]?.str) { execBody(f, v["body"]?.items) }
            "PLpgSQL_stmt_while" -> loop(f, v["label"]?.str, { cond(f, v["cond"]!!, line) }) { execBody(f, v["body"]?.items) }
            "PLpgSQL_stmt_fori" -> execFori(f, v, line)
            "PLpgSQL_stmt_fors" -> execFors(f, v, line)
            "PLpgSQL_stmt_foreach_a" -> execForeach(f, v, line)
            "PLpgSQL_stmt_exit" -> if (v["cond"] == null || cond(f, v["cond"]!!, line)) (if (v["is_exit"]?.let { it is Json.Bool && it.value } == true) Ctl.Exit(v["label"]?.str) else Ctl.Cont(v["label"]?.str)) else Ctl.Next
            "PLpgSQL_stmt_return" -> if (v["expr"] == null && returnedVariable(v) != null) Ctl.Ret(f.values[returnedVariable(v)!!]) else if (v["expr"] == null && f.fn?.let { outSlot(it) }?.let { it >= 0 } == true) Ctl.Ret(f.values[outSlot(f.fn!!)]) else if (v["expr"] == null && f.fn?.returnKind == ReturnKind.SCALAR) throw PgException("2F005", "control reached end of function without RETURN") else if (v["expr"] == null && f.trigger != null) throw PgException("2F005", "control reached end of trigger procedure without RETURN") else Ctl.Ret(v["expr"]?.let { e -> val (value, t) = evalExpr(f, e, line); f.fn?.returnType?.takeIf { f.fn.returnKind == ReturnKind.SCALAR }?.let { coerce(value, t, it) } ?: value })
            "PLpgSQL_stmt_return_next" -> { returnNext(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_return_query" -> { returnQuery(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_raise" -> { raise(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_assert" -> {
                if (!cond(f, v["cond"]!!, line)) throw PgException("P0004", v["message"]?.let { (evalExpr(f, it, line).first as String?) } ?: "assertion failed")
                Ctl.Next
            }
            "PLpgSQL_stmt_execsql" -> { execSql(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_perform" -> { val rows = runRows(f, v["expr"]!!["PLpgSQL_expr"]!!["query"]!!.str!!, line); f.rowCount = rows.size.toLong(); setFound(f, rows.isNotEmpty()); Ctl.Next }
            "PLpgSQL_stmt_dynexecute" -> { execDynamic(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_call" -> { runStatementText(f, v["expr"]!!["PLpgSQL_expr"]!!["query"]!!.str!!, line); Ctl.Next }
            "PLpgSQL_stmt_getdiag" -> { getDiag(f, v); Ctl.Next }
            "PLpgSQL_stmt_commit", "PLpgSQL_stmt_rollback" -> { s.plEndTransaction(k == "PLpgSQL_stmt_commit", v["chain"]?.let { it is Json.Bool && it.value } == true); Ctl.Next }
            "PLpgSQL_stmt_open" -> { openCursor(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_fetch" -> { fetchCursor(f, v, line); Ctl.Next }
            "PLpgSQL_stmt_close" -> { s.cursors.close(cursorName(f, v)); Ctl.Next }
            "PLpgSQL_stmt_forc" -> execForc(f, v, line)
            else -> unsupported("statement ${k.removePrefix("PLpgSQL_stmt_")}")
        }
    }

    private fun loop(f: PlFrame, label: String?, test: () -> Boolean = { true }, body: () -> Ctl): Ctl {
        while (test()) {
            when (val c = body()) {
                Ctl.Next -> {}
                is Ctl.Exit -> if (c.label == null || c.label == label) return Ctl.Next else return c
                is Ctl.Cont -> if (c.label == null || c.label == label) continue else return c
                is Ctl.Ret -> return c
            }
        }
        return Ctl.Next
    }

    private fun execCase(f: PlFrame, v: Json, line: Int): Ctl {
        v["t_expr"]?.let { te -> assignVar(f, ((v["t_varno"] as? Json.Num)?.int ?: 0), evalExpr(f, te, line).first) }
        for (w in v["case_when_list"]?.items ?: emptyList()) { val cw = w["PLpgSQL_case_when"]!!; if (cond(f, cw["expr"]!!, line)) return execBody(f, cw["stmts"]?.items) }
        if (v["have_else"]?.let { it is Json.Bool && it.value } == true) return execBody(f, v["else_stmts"]?.items)
        throw PgException("20000", "case not found").also { it.hint = "CASE statement is missing ELSE part." }
    }

    private fun execFori(f: PlFrame, v: Json, line: Int): Ctl {
        val vd = v["var"]!!["PLpgSQL_var"]!!
        val slot = f.program.datums.indexOfLast { it.kind == PlDatum.Kind.VAR && it.name == vd["refname"]!!.str && it.lineno == ((vd["lineno"] as? Json.Num)?.int ?: 0) }
        val lo = (evalExpr(f, v["lower"]!!, line).first as Number?)?.toLong() ?: throw PgException("22004", "lower bound of FOR loop cannot be null")
        val hi = (evalExpr(f, v["upper"]!!, line).first as Number?)?.toLong() ?: throw PgException("22004", "upper bound of FOR loop cannot be null")
        val step = v["step"]?.let { (evalExpr(f, it, line).first as Number?)?.toLong() } ?: 1L
        if (step <= 0) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "BY value of FOR loop must be greater than zero")
        val reverse = v["reverse"]?.let { it is Json.Bool && it.value } == true
        // REVERSE FOR i IN a..b counts down from a (the first expression) to b
        var i = lo
        val label = v["label"]?.str
        while (if (reverse) i >= hi else i <= hi) {
            assignVar(f, slot, i, Int8)
            when (val c = execBody(f, v["body"]?.items)) {
                Ctl.Next -> {}
                is Ctl.Exit -> if (c.label == null || c.label == label) break else return c
                is Ctl.Cont -> if (c.label == null || c.label == label) {} else return c
                is Ctl.Ret -> return c
            }
            i += if (reverse) -step else step
        }
        return Ctl.Next
    }

    private fun execFors(f: PlFrame, v: Json, line: Int): Ctl {
        val (cols, rows) = runResult(f, v["query"]?.get("PLpgSQL_expr")?.get("query")?.str ?: unsupported("FOR ... IN EXECUTE"), line)
        val target = v["var"]!!
        val label = v["label"]?.str
        f.rowCount = rows.size.toLong(); setFound(f, rows.isNotEmpty())
        for (r in rows) {
            assignRow(f, target, cols, r)
            when (val c = execBody(f, v["body"]?.items)) {
                Ctl.Next -> {}
                is Ctl.Exit -> if (c.label == null || c.label == label) break else return c
                is Ctl.Cont -> if (c.label == null || c.label == label) {} else return c
                is Ctl.Ret -> return c
            }
        }
        return Ctl.Next
    }

    // ---- cursors ---------------------------------------------------------------------------------------------------------------------

    private fun cursorSlot(v: Json) = (v["curvar"] as? Json.Num)?.int ?: 0

    /** The name a cursor variable holds (it must not be null). */
    private fun cursorName(f: PlFrame, v: Json): String {
        val slot = cursorSlot(v)
        return f.values[slot] as String? ?: throw PgException("22004", "cursor variable \"${f.program.datums[slot].name}\" is null")
    }

    /** `OPEN`: runs the query now and registers the cursor under the variable's name (a fresh `<unnamed portal N>` for an unbound variable that holds none). */
    private fun openCursor(f: PlFrame, v: Json, line: Int): Cursor {
        val slot = cursorSlot(v); val d = f.program.datums[slot]
        var name = f.values[slot] as String?
        val (cols, rows, sql) = when {
            d.cursorQuery != null -> {          // a bound cursor: its parameters are variables the query reads
                val argRow = d.cursorArgRow.takeIf { it >= 0 }?.let { f.program.datums[it] }
                val args = v["argquery"]?.get("PLpgSQL_expr")?.get("query")?.str
                if (argRow != null && args != null) {
                    val (cs, rs) = runResult(f, "select $args", line)
                    argRow.fields.forEachIndexed { i, (_, varno) -> assignVar(f, varno, rs.firstOrNull()?.getOrNull(i), cs.getOrNull(i)?.type) }
                } else if (argRow != null && argRow.fields.isNotEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "cursor \"${d.name}\" has arguments")
                else if (argRow == null && args != null) throw PgException(SqlState.SYNTAX_ERROR, "cursor \"${d.name}\" has no arguments")
                val (cs, rs) = runResult(f, d.cursorQuery, line); Triple(cs, rs, d.cursorQuery)
            }
            v["dynquery"] != null -> {
                val text = (evalExpr(f, v["dynquery"]!!, line).first as String?) ?: throw PgException("22004", "query string argument of EXECUTE is null")
                val params = (v["params"]?.items ?: emptyList()).map { evalExpr(f, it, line) }
                val p = s.prepare(text, params.map { if (it.second === UnknownType) null else it.second })
                val r = s.plRun(p, params.map { it.first }) as? Result.Rows ?: throw PgException("42601", "cannot open a non-SELECT query as a cursor")
                Triple(r.columns, r.rows, text)
            }
            else -> { val text = v["query"]!!["PLpgSQL_expr"]!!["query"]!!.str!!; val (cs, rs) = runResult(f, text, line); Triple(cs, rs, text) }
        }
        if (name == null) { name = if (d.cursorQuery != null) d.name!! else s.cursors.nextUnnamed(); f.values[slot] = name }          // a bound cursor opens under its own name, an unbound one under a fresh portal name
        val options = (v["cursor_options"] as? Json.Num)?.int ?: d.cursorOptions
        val c = Cursor(name, sql, cols, rows, options and 4 == 0, false, s.topXid)
        if (s.cursors.open.containsKey(name)) throw PgException("42P03", "cursor \"$name\" already in use")
        s.cursors.add(c)
        return c
    }

    private fun fetchCursor(f: PlFrame, v: Json, line: Int) {
        val c = s.cursors.get(cursorName(f, v))
        val kind = when ((v["direction"] as? Json.Num)?.int ?: 0) { 0 -> "FORWARD"; 1 -> "BACKWARD"; 2 -> "ABSOLUTE"; else -> "RELATIVE" }
        val raw = v["expr"]?.let { (evalExpr(f, it, line).first as Number?)?.toLong() } ?: (v["how_many"] as? Json.Num)?.text?.toLong() ?: 0L
        val count = if (raw == Long.MAX_VALUE || raw == Int.MIN_VALUE.toLong()) null else raw          // ALL: libpg_query writes FETCH_ALL as a 32-bit integer, so it arrives as -2147483648
        val rows = s.cursors.step(c, kind, count)
        val move = v["is_move"]?.let { it is Json.Bool && it.value } == true
        if (!move) assignRow(f, v["target"]!!, c.columns, rows.firstOrNull())
        setFound(f, rows.isNotEmpty())
    }

    /** `FOR rec IN bound_cursor [(args)] LOOP`: opens the cursor, runs the loop over its rows and closes it. */
    private fun execForc(f: PlFrame, v: Json, line: Int): Ctl {
        val c = openCursor(f, v, line)
        val label = v["label"]?.str
        try {
            f.rowCount = c.rows.size.toLong(); setFound(f, c.rows.isNotEmpty())
            for (r in c.rows) {
                assignRow(f, v["var"]!!, c.columns, r)
                when (val x = execBody(f, v["body"]?.items)) {
                    Ctl.Next -> {}
                    is Ctl.Exit -> if (x.label == null || x.label == label) break else return x
                    is Ctl.Cont -> if (x.label == null || x.label == label) {} else return x
                    is Ctl.Ret -> return x
                }
            }
        } finally { if (s.cursors.open[c.name] === c) s.cursors.close(c.name) }
        return Ctl.Next
    }

    private fun execForeach(f: PlFrame, v: Json, line: Int): Ctl {
        val (arr, arrType) = evalExpr(f, v["expr"]!!, line)
        val slot = ((v["varno"] as? Json.Num)?.int ?: 0); val label = v["label"]?.str
        val elementFields = ((arrType as? ArrayType)?.element as? RecordType)?.fields
        val slice = (v["slice"] as? Json.Num)?.int ?: 0
        val items = (arr as List<*>?) ?: emptyList<Any?>()
        val varIsArray = f.program.datums.getOrNull(slot)?.type is ArrayType
        if (slice > 0 && !varIsArray) throw PgException("42804", "FOREACH ... SLICE loop variable must be of an array type")
        if (slice == 0 && varIsArray) throw PgException("42804", "FOREACH loop variable must not be of an array type")
        val dims = ArrayValues.dims(items)
        if (slice > 0 && items.isNotEmpty() && slice > dims.size) throw PgException("2202E", "slice dimension ($slice) is out of the valid range 0..${dims.size}")
        // SLICE n walks the array in pieces of its last n dimensions (lower bounds start again at 1); without SLICE every element in storage order
        val pieces: List<Any?> = if (slice == 0 || items.isEmpty()) items else {
            val sliceDims = dims.takeLast(slice).toIntArray(); val size = sliceDims.fold(1) { a, b -> a * b }
            items.chunked(size).map { ArrayValues.make(sliceDims, IntArray(slice) { 1 }, it) }
        }
        val recordVar = (f.program.datums.getOrNull(slot)?.type as? RecordType)?.fields?.isEmpty() == true          // `declare r record`: it takes the shape of each element
        for (e in pieces) {
            f.values[slot] = if (slice == 0 && recordVar && elementFields != null && e is List<*> && e !is PlRecord) PlRecord(elementFields, e.toTypedArray()) else e
            when (val c = execBody(f, v["body"]?.items)) {
                Ctl.Next -> {}
                is Ctl.Exit -> if (c.label == null || c.label == label) break else return c
                is Ctl.Cont -> if (c.label == null || c.label == label) {} else return c
                is Ctl.Ret -> return c
            }
        }
        return Ctl.Next
    }

    // ---- expressions and SQL ---------------------------------------------------------------------------------------------------------------

    private fun exprText(e: Json): Pair<String, Int> { val x = e["PLpgSQL_expr"]!!; return x["query"]!!.str!! to ((x["parseMode"] as? Json.Num)?.int ?: 0) }

    /** The SQL a PL/pgSQL expression stands for: `select <expr>`, or for an assignment the right-hand side. */
    private fun sqlOf(text: String, mode: Int): String = when (mode) {
        2 -> "select $text"
        3, 4, 5 -> "select " + text.substring(Regex(""":=|=""").find(text)!!.range.last + 1)
        else -> text
    }

    private fun prepared(f: PlFrame, sql: String, line: Int, types: List<PgType?> = emptyList()): Prepared {
        val key = "$line:$sql:${types.size}"
        plans(f.program)[key]?.let { p -> if (p.generation < 0 || p.generation == s.db.schemaGeneration.get()) return p }      // a schema change since: analyze again, with the variables in scope
        return s.withPlScope(PlScope(f, line, f.fn?.name)) { s.prepare(sql, types) }.also { plans(f.program)[key] = it }
    }

    private fun runResult(f: PlFrame, sql: String, line: Int, params: List<Any?> = emptyList(), types: List<PgType?> = emptyList()): Pair<List<ColumnInfo>, List<Array<Any?>>> {
        val p = prepared(f, sql, line, types)
        val r = s.plRun(p, params)
        f.rowCount = (r as? Result.Command)?.count ?: (r as? Result.Rows)?.rows?.size?.toLong() ?: 0
        return if (r is Result.Rows) r.columns to r.rows else emptyList<ColumnInfo>() to emptyList()
    }

    private fun runRows(f: PlFrame, sql: String, line: Int): List<Array<Any?>> = runResult(f, sql, line).second

    /** A statement with no result data used (CALL, ...). */
    private fun runStatementText(f: PlFrame, sql: String, line: Int) { val p = prepared(f, sql, line); s.plRun(p, emptyList()) }

    private fun evalSql(f: PlFrame, sql: String, line: Int): Any? = evalSqlTyped(f, sql, line).first
    private fun evalSqlTyped(f: PlFrame, sql: String, line: Int): Pair<Any?, PgType> {
        val (cols, rows) = runResult(f, sql, line)
        return (rows.firstOrNull()?.getOrNull(0)) to (cols.firstOrNull()?.type ?: Text)
    }

    private fun evalExpr(f: PlFrame, e: Json, line: Int): Pair<Any?, PgType> { val (t, m) = exprText(e); return evalSqlTyped(f, sqlOf(t, m), line) }

    private fun cond(f: PlFrame, e: Json, line: Int): Boolean = evalExpr(f, e, line).first == true

    private fun coerce(v: Any?, from: PgType, to: PgType): Any? = if (v == null || from === to) v else BCast.convert(v, from, to, true, s.session)

    /** A record variable's value from a row value: the declared composite type names (and converts) the fields; otherwise the row's own field names are kept. */
    private fun toPlRecord(v: Any?, from: PgType?, declared: RecordType?): PlRecord? {
        if (v == null) return null
        val values = (v as? List<*>)?.toTypedArray() ?: return null
        val src = (v as? PlRecord)?.columns ?: (from as? RecordType)?.fields ?: values.indices.map { "f${it + 1}" to (Text as PgType) }
        if (declared == null || declared.fields.isEmpty()) return v as? PlRecord ?: PlRecord(src, values.copyOf())
        if (values.size != declared.fields.size) throw PgException(SqlState.DATATYPE_MISMATCH, "cannot assign a row of ${values.size} fields to ${TypeSupport.display(declared)}")
        val known = v is PlRecord || from is RecordType
        return PlRecord(declared.fields, Array(values.size) { i -> values[i]?.let { x -> if (!known || src[i].second.oid == declared.fields[i].second.oid) x else BCast.convert(x, src[i].second, declared.fields[i].second, true, s.session) } })
    }

    /** Stores a record variable; statements compiled against another record shape are forgotten, since they read the old field types. */
    private fun setRecord(f: PlFrame, slot: Int, rec: PlRecord?) {
        val old = f.values[slot] as? PlRecord
        if (rec != null && old != null && (old.columns.size != rec.columns.size || old.columns.indices.any { old.columns[it].first != rec.columns[it].first || old.columns[it].second.oid != rec.columns[it].second.oid })) plans(f.program).clear()
        else if (old == null && rec != null && plans(f.program).isNotEmpty() && f.program.datums[slot].type == null) plans(f.program).clear()
        f.values[slot] = rec
    }

    private fun assignVar(f: PlFrame, slot: Int, v: Any?, from: PgType? = null) {
        val d = f.program.datums.getOrNull(slot) ?: return
        if (d.kind == PlDatum.Kind.REC) { setRecord(f, slot, toPlRecord(v, from, d.type as? RecordType)); return }
        f.values[slot] = if (d.kind == PlDatum.Kind.VAR && d.type != null && from != null) coerce(v, from, d.type) else v
    }

    private fun setFound(f: PlFrame, v: Boolean) { val i = f.program.datums.indexOfFirst { it.name == "found" && it.kind == PlDatum.Kind.VAR }; if (i >= 0) f.values[i] = v }

    private fun assign(f: PlFrame, v: Json, line: Int) {
        val (text, mode) = exprText(v["expr"]!!)
        val lhs = text.substring(0, Regex(""":=|=""").find(text)!!.range.first).trim()
        val (value, type) = evalSqlTyped(f, sqlOf(text, mode), line)
        val slot = ((v["varno"] as? Json.Num)?.int ?: 0)
        val d = f.program.datums[slot]
        when {
            lhs.contains('[') && d.kind == PlDatum.Kind.VAR -> {
                val subs = Regex("""\[([^\]]*)]""").findAll(lhs).map { (evalSql(f, "select " + it.groupValues[1], line) as Number).toInt() }.toList()
                if (subs.size != 1) unsupported("assignment to a multi-dimensional array element")
                val elem = (d.type as? ArrayType)?.element ?: Text
                val list = ((f.values[slot] as List<*>?) ?: emptyList<Any?>()).toMutableList<Any?>()
                while (list.size < subs[0]) list.add(null)
                list[subs[0] - 1] = coerce(value, type, elem); f.values[slot] = list
            }
            d.kind == PlDatum.Kind.RECFIELD -> {
                val declared = f.program.datums[d.parent].type as? RecordType
                val rec = (f.values[d.parent] as? PlRecord ?: declared?.let { dt -> PlRecord(dt.fields, arrayOfNulls(dt.fields.size)).also { f.values[d.parent] = it } }) ?: throw PgException("55000", "record \"${f.program.datums[d.parent].name}\" is not assigned yet")
                val ci = rec.columns.indexOfFirst { it.first == d.fieldName }.also { if (it < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "record \"${f.program.datums[d.parent].name}\" has no field \"${d.fieldName}\"") }
                rec.values[ci] = coerce(value, type, rec.columns[ci].second)
            }
            else -> assignVar(f, slot, value, type)
        }
    }

    /** Stores a result row into a FOR/INTO target: one record, or a list of variables. */
    private fun assignRow(f: PlFrame, target: Json, cols: List<ColumnInfo>, row: Array<Any?>?) {
        val (k, t) = (target as Json.Obj).fields.entries.first()
        when (k) {
            "PLpgSQL_rec" -> { val slot = (t["dno"] as? Json.Num)?.int ?: 0; val declared = f.program.datums[slot].type as? RecordType
                setRecord(f, slot, row?.let { if (declared != null && declared.fields.isNotEmpty()) toPlRecord(PlRecord(cols.map { c -> c.name to c.type }, it.copyOf()), null, declared) else PlRecord(cols.map { c -> c.name to c.type }, it.copyOf()) }) }
            "PLpgSQL_row" -> {
                val fields = t["fields"]!!.items
                for ((i, fld) in fields.withIndex()) assignVar(f, ((fld["varno"] as? Json.Num)?.int ?: 0), row?.getOrNull(i), cols.getOrNull(i)?.type)
            }
            "PLpgSQL_var" -> {
                val slot = f.program.datums.indexOfLast { it.name == t["refname"]!!.str }
                assignVar(f, slot, row?.getOrNull(0), cols.getOrNull(0)?.type)
            }
            else -> unsupported("INTO target $k")
        }
    }

    private fun execSql(f: PlFrame, v: Json, line: Int) {
        val sql = v["sqlstmt"]!!["PLpgSQL_expr"]!!["query"]!!.str!!
        val (cols, rows) = runResult(f, sql, line)
        val into = v["into"]?.let { it is Json.Bool && it.value } == true
        if (into) intoTarget(f, v, cols, rows)
        else {
            if (cols.isNotEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "query has no destination for result data").also { it.hint = "If you want to discard the results of a SELECT, use PERFORM instead." }
            setFound(f, f.rowCount > 0)
        }
    }

    private fun intoTarget(f: PlFrame, v: Json, cols: List<ColumnInfo>, rows: List<Array<Any?>>) {
        val strict = v["strict"]?.let { it is Json.Bool && it.value } == true
        if (strict && rows.isEmpty()) throw PgException("P0002", "query returned no rows")
        if (strict && rows.size > 1) throw PgException("P0003", "query returned more than one row").also { it.hint = "Make sure the query returns a single row, or use LIMIT 1." }
        setFound(f, rows.isNotEmpty())
        assignRow(f, v["target"]!!, cols, rows.firstOrNull())
    }

    private fun execDynamic(f: PlFrame, v: Json, line: Int) {
        val sql = (evalExpr(f, v["query"]!!, line).first as String?) ?: throw PgException("22004", "query string argument of EXECUTE is null")
        val params = (v["params"]?.items ?: emptyList()).map { evalExpr(f, it, line) }
        val p = s.prepare(sql, params.map { if (it.second === UnknownType) null else it.second })
        val r = s.plRun(p, params.map { it.first })
        f.rowCount = (r as? Result.Command)?.count ?: (r as? Result.Rows)?.rows?.size?.toLong() ?: 0
        val into = v["into"]?.let { it is Json.Bool && it.value } == true
        if (into && r is Result.Rows) intoTarget(f, v, r.columns, r.rows) else setFound(f, f.rowCount > 0)
    }

    /**
     * The datum a `RETURN` or `RETURN NEXT` names when it returns a variable: `retvarno`, which the parser leaves out when it is 0, and which is -1 when the
     * statement returns an expression or nothing. So no `retvarno` and no expression means datum 0.
     */
    private fun returnedVariable(v: Json): Int? {
        val n = (v["retvarno"] as? Json.Num)?.int
        return if (n != null) n.takeIf { it >= 0 } else if (v["expr"] == null) 0 else null
    }

    private fun returnNext(f: PlFrame, v: Json, line: Int) {
        val fn = f.fn ?: unsupported("RETURN NEXT here")
        val e = v["expr"]
        if (fn.returnKind == ReturnKind.SET_SCALAR) {
            val (x, t) = if (e != null) evalExpr(f, e, line)
                else (returnedVariable(v) ?: unsupported("RETURN NEXT without a value")).let { slot -> f.values[slot] to (f.program.datums[slot].type ?: fn.returnType!!) }
            if (fn.returnType is RecordType) { f.resultRows += ((recordResult(fn, x) as List<*>?) ?: throw PgException("42804", "RETURN NEXT needs a record here")).toTypedArray(); return }
            f.resultRows += arrayOf(coerce(x, t, fn.returnType!!)); return
        }
        // `RETURN NEXT rec` of a record or row variable names the variable instead of carrying an expression
        val recVar = if (e == null && fn.returnKind != ReturnKind.SET_SCALAR && fn.params.none { it.mode == "TABLE" || it.mode == "OUT" || it.mode == "INOUT" }) returnedVariable(v) else null
        if (recVar != null) {
            val x = f.values[recVar]
            f.resultRows += (x as? PlRecord)?.values?.copyOf() ?: (x as? List<*>)?.toTypedArray() ?: throw PgException("42804", "RETURN NEXT needs a record here")
        } else if (e == null) {
            // the OUT/TABLE columns, by name
            f.resultRows += fn.params.withIndex().filter { it.value.mode == "TABLE" || it.value.mode == "OUT" || it.value.mode == "INOUT" }.map { f.values[it.index] }.toTypedArray()
        } else {
            val (x, _) = evalExpr(f, e, line)
            val values = (x as? PlRecord)?.values?.copyOf() ?: (x as? List<*>)?.toTypedArray() ?: throw PgException("42804", "RETURN NEXT needs a record here")
            f.resultRows += values
        }
    }

    private fun returnQuery(f: PlFrame, v: Json, line: Int) {
        val fn = f.fn ?: unsupported("RETURN QUERY here")
        val (cols, rows) = if (v["query"] != null) runResult(f, v["query"]!!["PLpgSQL_expr"]!!["query"]!!.str!!, line)
        else {
            val sql = evalExpr(f, v["dynquery"]!!, line).first as String? ?: throw PgException("22004", "query string argument of EXECUTE is null")
            val params = (v["params"]?.items ?: emptyList()).map { evalExpr(f, it, line) }
            val r = s.plRun(s.prepare(sql, params.map { if (it.second === UnknownType) null else it.second }), params.map { it.first }) as? Result.Rows ?: unsupported("RETURN QUERY EXECUTE of a statement without rows")
            r.columns to r.rows
        }
        val targetTypes = if (fn.returnKind == ReturnKind.SET_SCALAR) ((fn.returnType as? RecordType)?.fields?.map { it.second } ?: listOf(fn.returnType!!)) else fn.params.filter { it.mode == "TABLE" || it.mode == "OUT" }.map { it.type }.ifEmpty { fn.columns.map { it.second } }   // `returns setof some_table` has its columns on the function, not as parameters
        for (r in rows) f.resultRows += Array(targetTypes.size) { i -> coerce(r.getOrNull(i), cols.getOrNull(i)?.type ?: Text, targetTypes[i]) }
    }

    // ---- RAISE, GET DIAGNOSTICS ----------------------------------------------------------------------------------------------------------

    private fun raise(f: PlFrame, v: Json, line: Int) {
        val level = (v["elog_level"] as? Json.Num)?.int ?: 21
        val condname = v["condname"]?.str
        if (v["message"] == null && condname == null && (v["options"]?.items?.isEmpty() != false)) {
            // RAISE; re-raises the exception being handled
            throw f.currentException ?: throw PgException("0Z002", "RAISE without parameters cannot be used outside an exception handler")
        }
        var sqlstate = condname?.let { PlConditions.sqlStateOf(it) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized exception condition \"$it\"") }
        var message: String? = v["message"]?.str?.let { format(it, (v["params"]?.items ?: emptyList()).map { p -> evalExpr(f, p, line) }) }
        var detail: String? = null; var hint: String? = null
        var constraint: String? = null; var table: String? = null; var column: String? = null; var schema: String? = null
        for (o in v["options"]?.items ?: emptyList()) {
            val ro = o["PLpgSQL_raise_option"]!!
            val value = evalExpr(f, ro["expr"]!!, line).first?.toString()
            when ((ro["opt_type"] as? Json.Num)?.int ?: 0) {
                0 -> sqlstate = PlConditions.sqlStateOf(value ?: "") ?: value
                1 -> message = value; 2 -> detail = value; 3 -> hint = value
                4 -> column = value; 5 -> constraint = value; 7 -> table = value; 8 -> schema = value
            }
        }
        val state = sqlstate ?: if (level >= 21) "P0001" else "00000"
        val text = message ?: PlConditions.nameOf(state)
        if (level >= 21) throw PgException(state, text).also { it.detail = detail; it.hint = hint; it.constraint = constraint; it.table = table; it.column = column; it.schema = schema }
        val severity = when (level) { 15 -> "LOG"; 17 -> "INFO"; 18 -> "NOTICE"; 19 -> "WARNING"; else -> "DEBUG" }
        if (level >= 15) s.notices += PgNotice(severity, state, text, detail, hint)
    }

    private fun format(fmt: String, params: List<Pair<Any?, PgType>>): String {
        val sb = StringBuilder(); var i = 0; var n = 0
        while (i < fmt.length) {
            val c = fmt[i]
            if (c == '%') {
                if (i + 1 < fmt.length && fmt[i + 1] == '%') { sb.append('%'); i += 2; continue }
                if (n >= params.size) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "too few parameters specified for RAISE")
                val (v, t) = params[n++]; sb.append(if (v == null) "<NULL>" else t.format(v, s.session)); i++
            } else { sb.append(c); i++ }
        }
        if (n < params.size) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "too many parameters specified for RAISE")
        return sb.toString()
    }

    private fun getDiag(f: PlFrame, v: Json) {
        val stacked = v["is_stacked"]?.let { it is Json.Bool && it.value } == true
        for (it in v["diag_items"]?.items ?: emptyList()) {
            val d = it["PLpgSQL_diag_item"]!!; val slot = ((d["target"] as? Json.Num)?.int ?: 0); val e = f.currentException
            val value: Any? = when (d["kind"]!!.str) {
                "ROW_COUNT" -> f.rowCount; "RESULT_OID" -> 0L; "PG_CONTEXT" -> ""
                "MESSAGE_TEXT" -> if (stacked) e?.message else null
                "RETURNED_SQLSTATE" -> if (stacked) e?.sqlState else null
                "PG_EXCEPTION_DETAIL" -> e?.detail; "PG_EXCEPTION_HINT" -> e?.hint; "PG_EXCEPTION_CONTEXT" -> ""
                "CONSTRAINT_NAME" -> e?.constraint; "COLUMN_NAME" -> e?.column; "TABLE_NAME" -> e?.table; "SCHEMA_NAME" -> e?.schema; "DATATYPE_NAME" -> null
                else -> unsupported("diagnostics item ${d["kind"]!!.str}")
            }
            f.values[slot] = if (value is Long && f.program.datums[slot].type?.let { it === Int4 || it === Int2 } == true) coerce(value, Int8, f.program.datums[slot].type!!) else value
        }
    }
}
