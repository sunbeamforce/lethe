// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.Snapshot
import com.sunbeamforce.lethe.engine.storage.TransactionManager
import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.*
import com.sunbeamforce.lethe.sql.Statement as S
import java.time.ZoneId
import java.time.ZoneOffset

/** An in-memory database and the factory for sessions on it. */
/** Lets a session create and drop whole databases; implemented by the server that owns all of them. */
internal interface DatabaseHost {
    public fun createDatabase(name: String, template: String?)
    public fun dropDatabase(name: String, ifExists: Boolean, force: Boolean)
}

/**
 * [clockMillis] replaces the wall clock (a controllable clock for tests, in milliseconds); by default time has microsecond resolution.
 */
internal class Engine(public val database: Database = Database(), private val clockMillis: (() -> Long)? = null, internal val version: PostgresVersion = PostgresVersion.default) {
    /** Set when this engine is one of several databases served together. */
    internal var host: DatabaseHost? = null
    internal fun connect(): EngineSession = EngineSession(this)
    internal companion object { val pids = java.util.concurrent.atomic.AtomicInteger(1000) }
    internal fun nowMicros(): Long = (clockMillis?.let { it() * 1000 } ?: java.time.Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1000 }) - 946_684_800_000_000L
}

/**
 * One connection's state: settings, the current transaction and the DDL undo log. Not thread-safe; one thread uses a session at a time.
 * Statement work is split by kind: [Ddl], [Dml] and [Queries].
 */
internal class EngineSession internal constructor(internal val engine: Engine) : EvalEnv {
    internal val db get() = engine.database
    /** The backend process id this session reports (`pg_backend_pid()`, the cancel key's pid, `pg_stat_activity.pid`). */
    override val pid: Int = Engine.pids.incrementAndGet()
    init { db.sessions[pid] = this }
    /** Unregisters the session (called when the connection ends); an open transaction is rolled back. */
    internal fun close() { db.advisory.releaseEverything(pid); db.tableLocks.releaseEverything(pid); db.ssi.end(pid); db.notifier.remove(this); notificationWaker = null; db.sessions.remove(pid); if (explicit) { explicit = false; failed = false; runCatching { finish(false) } }; dropTempObjects(); tempSchema?.let { db.removeSchema(it); db.removeSchema("pg_toast_temp_$pid"); db.schemaGeneration.incrementAndGet() } }

    // what `pg_stat_activity` and `pg_locks` report about this session
    @Volatile internal var activityState: String = "idle"
    @Volatile internal var waitingForXid: Long = 0
    /** The oldest transaction id this session's running statement (or open repeatable-read transaction) may still look at; 0 when it is idle. The vacuum keeps what is newer. */
    @Volatile internal var pinnedHorizon: Long = 0
    private var txPin = 0L
    /** Does the snapshot this session works from (its transaction snapshot, or none while it sits idle) already see the effects of [xid]? Used to decide whether a deleted version can still matter to it. */
    internal fun seesForPruning(xid: Long, running: Boolean = false): Boolean = rrBase?.sees(xid) ?: (running || pinnedHorizon == 0L)          // [running]: the session that is itself executing the statement (its own snapshot is the statement's, taken just now)
    // LISTEN / NOTIFY: the session's effective listen set (committed to the registry when the transaction ends), the notifications queued by the open transaction, and what is waiting to be sent to the client
    internal val listening = LinkedHashSet<String>()
    private var listenDirty = false
    private val pendingNotify = LinkedHashSet<Pair<String, String>>()
    internal val inbox = java.util.concurrent.ConcurrentLinkedQueue<Notification>()
    /** Set by the server: called (from the notifying session's thread) when [inbox] received something. */
    internal @Volatile var notificationWaker: (() -> Unit)? = null
    internal fun wakeForNotifications() { notificationWaker?.invoke() }
    /** Takes what has been delivered to this session since the last call (embedded users poll this; the server pushes it to the client). */
    internal fun drainNotifications(): List<Notification> { val out = ArrayList<Notification>(); while (true) out += inbox.poll() ?: break; return out }

    override fun sleep(seconds: Double) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (true) { checkCancel(); val left = end - System.nanoTime(); if (left <= 0) return; Thread.sleep(minOf(left / 1_000_000 + 1, 10)) }
    }

    // cancellation: `pg_cancel_backend`, a pgwire CancelRequest, and `statement_timeout` all end the running statement with 57014 at the next check
    @Volatile private var cancelRequested = false
    @Volatile private var terminateRequested = false
    private var statementDeadline = 0L          // System.nanoTime of the statement_timeout deadline, 0 for none
    private var tickCount = 0
    /** Asks the running statement (if any) to stop. */
    internal fun requestCancel() {
        cancelRequested = true
        mgr.wakeAll(); db.advisory.wakeAll(); waitMonitor?.let { m -> synchronized(m) { (m as Object).notifyAll() } }    // wake whatever the statement waits on
    }
    /** The monitor a row-lock queue wait is parked on, so a cancel can wake it. */
    @Volatile internal var waitMonitor: Any? = null
    /** Set by the server: closes the connection (`pg_terminate_backend`). */
    internal @Volatile var terminator: (() -> Unit)? = null
    internal fun requestTerminate() { terminateRequested = true; requestCancel(); terminator?.invoke() }
    override fun injectFault(sqlState: String, pattern: String?, times: Int) = try { db.faults.inject(sqlState, pattern, times) } catch (e: IllegalArgumentException) { throw PgException(SqlState.INVALID_PARAMETER_VALUE, e.message ?: "invalid fault") }
    override fun clearFaults() = db.faults.clear()
    override fun relationName(oid: Long): String {
        db.allSequences().firstOrNull { db.oidOf(it.second) == oid }?.let { return it.first + "." + it.second.name }
        db.allTables().firstOrNull { db.oidOf(it) == oid }?.let { return it.schema + "." + it.name }
        db.allViews().firstOrNull { db.oidOf(it) == oid }?.let { return it.schema + "." + it.name }
        for (t in db.allTables()) {          // an index is a relation too
            t.constraints.firstOrNull { db.oidOf(it) == oid }?.let { return t.schema + "." + it.name }
            t.plainIndexes.entries.firstOrNull { db.oidOf(it) == oid }?.let { return t.schema + "." + it.key }
            t.exclusions.firstOrNull { db.oidOf(Pair(it, "index")) == oid }?.let { return t.schema + "." + it.name }
        }
        Catalogs.catalogRelationName(oid)?.let { return it }
        throw PgException(SqlState.UNDEFINED_TABLE, "relation with OID $oid does not exist")
    }
    /** What `regclass` output prints: the name quoted when it needs it, with its schema only when the name alone would not find it. */
    override fun relationDisplay(oid: Long): String {
        val full = relationName(oid); val dot = full.indexOf('.')
        val schema = full.substring(0, dot); val name = full.substring(dot + 1)
        val visible = try { relationOid(Library.quoteIdent(name)) == oid } catch (e: PgException) { false }
        return (if (visible) "" else Library.quoteIdent(schema) + ".") + Library.quoteIdent(name)
    }
    private val userTypeLookup: (String) -> PgType? = { n -> db.enumType(n) ?: db.domainType(n) ?: db.compositeType(n) ?: db.rangeTypeNamed(n) ?: (if (n == "citext" && db.extensions.containsKey("citext")) Citext else if (n == "hstore" && db.extensions.containsKey("hstore")) Hstore else if (db.extensions.containsKey("ltree")) when (n) { "ltree" -> LtreeType; "lquery" -> LqueryType; "ltxtquery" -> LtxtqueryType; else -> null } else null) }
    /** Makes this session the one whose statement runs on the current thread (for what it can see of uncommitted DDL and of user-defined types). */
    /**
     * `max_stack_depth` as bytes (`100kB`, `2MB`, or a bare number of kilobytes), and from it how many levels of JSON a text may nest
     * (about 160 bytes of the server's stack each).
     */
    private fun jsonNestingLimit(): Int {
        val text = (settings["max_stack_depth"] ?: "2MB").trim()
        val digits = text.takeWhile { it.isDigit() }.toLongOrNull() ?: return 13_000
        val bytes = when (text.drop(digits.toString().length).trim().lowercase()) {
            "mb" -> digits * 1024 * 1024
            "gb" -> digits * 1024 * 1024 * 1024
            "b" -> digits
            else -> digits * 1024
        }
        return (bytes / 160).coerceIn(100L, 1_000_000L).toInt()
    }

    private fun enter() {
        JsonReader.nestingLimit.set(jsonNestingLimit())
        db.viewer.set(this); TypeSupport.userTypes.set(userTypeLookup); PlScopes.session.set(this); TextCollation.resolver.set(collationBase)
        RegClass.resolver.set { n -> relationOid(n) }
        RegObjects.resolver.set { kind, text -> regObject(kind, text) }
        RegObjects.namer.set { kind, oid -> regName(kind, oid) }
    }
    private val collationBase: (String) -> String? = { n -> userCollation(n)?.base }
    /** The text search configuration a name (as written, maybe with a schema) stands for among those CREATE TEXT SEARCH CONFIGURATION made, or null. */
    internal fun userTsConfig(written: String): UserTsConfig? {
        if (db.allTsConfigs().isEmpty()) return null
        val parts = try { QualifiedNames.parse(written) } catch (e: PgException) { return null }
        if (parts.size == 2) return db.allTsConfigs().firstOrNull { it.schema == schemaFor(parts[0]) && it.name == parts[1] }
        return relationPath().firstNotNullOfOrNull { sch -> db.allTsConfigs().firstOrNull { it.schema == sch && it.name == parts.last() } }
    }

    /** The collation a name (as written, maybe with a schema) stands for among those CREATE COLLATION made, or null. */
    internal fun userCollation(written: String): UserCollation? {
        if (db.allCollations().isEmpty()) return null
        val parts = try { QualifiedNames.parse(written) } catch (e: PgException) { return null }
        if (parts.size == 2) return db.allCollations().firstOrNull { it.schema == schemaFor(parts[0]) && it.name == parts[1] }
        val path = relationPath()
        return path.firstNotNullOfOrNull { sch -> db.allCollations().firstOrNull { it.schema == sch && it.name == parts.last() } }
    }

    // ---- user-defined functions and PL/pgSQL ---------------------------------------------------------------------------------------------
    internal val plFrames = java.util.ArrayDeque<PlFrame>()
    private val pl by lazy { PlInterpreter(this) }
    internal val triggers = Triggers(this) { pl }
    /** Notices (RAISE NOTICE and friends) waiting to be sent to the client. */
    internal val notices = ArrayList<PgNotice>()
    /** Takes the notices raised since the last call. */
    internal fun drainNotices(): List<PgNotice> { if (notices.isEmpty()) return emptyList(); val out = notices.toList(); notices.clear(); return out }

    override fun plFrame(): PlFrame = plFrames.peekLast() ?: throw PgException("55000", "no PL/pgSQL function is running")
    override fun callFunction(fn: UserFunction, args: List<Any?>): Any? = enforce.invoke(fn) { pl.call(fn, args) }
    override fun callSetFunction(fn: UserFunction, args: List<Any?>): List<Array<Any?>> = enforce.invoke(fn) { pl.callSet(fn, args) }

    internal fun <T> withPlScope(scope: PlScope, body: () -> T): T { val saved = PlScopes.current.get(); PlScopes.current.set(scope); try { return body() } finally { PlScopes.current.set(saved) } }
    internal fun parseSql(sql: String): List<S> = parse(sql)
    internal fun prepareStatement(stmt: S, sql: String, paramTypes: List<PgType>, strictSequences: Boolean = false): Prepared {
        enter()
        val analyzer = Analyzer(session, HashMap<Int, PgType>().also { m -> paramTypes.forEachIndexed { i, t -> m[i + 1] = t } }).also { it.strictSequences = strictSequences }
        return bindStatement(stmt, analyzer, sql)
    }
    /** Checks a new function's body for syntax errors, as `CREATE FUNCTION` does. */
    internal fun checkFunctionBody(fn: UserFunction) {
        enter()
        // check_function_bodies = off skips the whole check of a text body (even the syntax); a BEGIN ATOMIC or RETURN body is always analysed
        if (fn.sqlBody == null && settings["check_function_bodies"] == "off") return
        if (fn.language == "plpgsql") pl.program(fn) else pl.checkSqlBody(fn)
    }

    internal fun resolveTypeName(name: String): PgType? {
        enter()
        val stmt = parse("select null::$name").singleOrNull() as? S.Select ?: return null
        val e = ((stmt.items.singleOrNull() as? com.sunbeamforce.lethe.sql.SelectItem.Item)?.expr as? com.sunbeamforce.lethe.sql.Expr.Cast) ?: return null
        return TypeSupport.unwrap(TypeSupport.resolve(e.type))
    }

    /** Runs a statement that a function body issues: inside the calling statement's transaction, without starting or ending one. */
    internal fun plRun(p: Prepared, params: List<Any?>): Result {
        db.faults.check(p.sql)
        return p.run(params)           // the interpreter recompiles its own statements when the schema changed (PlInterpreter.prepared)
    }

    /** True while procedures may end the transaction: a top-level `CALL` or `DO` outside a transaction block, reached only through procedures. */
    internal var txControlOk = false
    private var subtransactionDepth = 0
    /** Not inside BEGIN ... COMMIT or a multi-statement query: the implicit transaction of a single statement does not count. */
    private fun outsideTransactionBlock() = !explicit || (implicit && !implicitBlock)

    /** `COMMIT` or `ROLLBACK` (optionally `AND CHAIN`) inside a procedure: ends the transaction the `CALL` runs in and starts the next one. */
    internal fun plEndTransaction(commit: Boolean, chain: Boolean) {
        if (subtransactionDepth > 0) throw PgException("2D000", "cannot ${if (commit) "commit" else "roll back"} while a subtransaction is active")
        if (!txControlOk) throw PgException("2D000", "invalid transaction termination")
        val iso = txIsolation; val ro = txReadOnly; val def = txDeferrable
        try { finish(commit) }
        finally {
            xid = mgr.begin(); family.clear(); family += xid; txStart = engine.nowMicros(); xactStartMicros = txStart          // the statement goes on in a new transaction, as if it were a new autocommit statement
            if (chain) { txIsolation = iso; txReadOnly = ro; txDeferrable = def }
        }
    }

    /** Runs [body] as a sub-transaction: if it throws, everything it did is undone and the exception propagates (an EXCEPTION block catches it), as a savepoint would. */
    internal fun <T> subtransaction(body: () -> T): T {
        val familyIndex = family.size; val undoIndex = undo.size; val parentXid = xid
        xid = mgr.begin(family[0]); family += xid
        subtransactionDepth++
        try { return body() }
        catch (e: PgException) {
            mgr.abortAll(family.subList(familyIndex, family.size).toList()); db.advisory.wakeAll(); db.tableLocks.wakeAll()
            while (family.size > familyIndex) family.removeAt(family.size - 1)
            while (undo.size > undoIndex) undo.removeAt(undo.size - 1).invoke()
            xid = mgr.begin(family[0]); family += xid
            throw e
        } finally { subtransactionDepth-- }
    }

    private var viewDepth = 0
    /** Runs a view's stored query against the catalog as it is now. */
    internal fun viewRows(v: View, snap: com.sunbeamforce.lethe.engine.storage.Snapshot): List<Array<Any?>> {
        if (++viewDepth > 32) { viewDepth = 0; throw PgException("54001", "stack depth limit exceeded").also { it.hint = "A view that reads itself cannot be expanded." } }
        try { return enforce.asViewOwner(v) { queries.planBound(v.query, v.bindings, Analyzer(session), v.columnAliases).run(EvalContext(emptyArray(), this), snap) } } finally { if (viewDepth > 0) viewDepth-- }
    }
    override fun tick() { if (cancelRequested || terminateRequested || (statementDeadline != 0L && (++tickCount and 0xFF) == 0)) checkCancel() }
    internal fun checkCancel() {
        if (terminateRequested) throw PgException("57P01", "terminating connection due to administrator command")
        if (cancelRequested) { cancelRequested = false; throw PgException("57014", "canceling statement due to user request") }
        val d = statementDeadline
        if (d != 0L && System.nanoTime() - d >= 0) { statementDeadline = 0; throw PgException("57014", "canceling statement due to statement timeout") }
    }
    override fun cancelBackend(target: Int, terminate: Boolean): Boolean {
        val s = db.sessions[target] ?: return false
        if (enforce.active()) {
            val who = db.inheritedRoles(enforce.role()); val victim = s.sessionUserName()
            val verb = if (terminate) "terminate processes" else "cancel queries"
            fun refuse(detail: String): Nothing = throw PgException("42501", if (terminate) "permission denied to terminate process" else "permission denied to cancel query").withDetail(detail)
            if (db.isSuper(victim)) refuse("Only roles with the SUPERUSER attribute may $verb of roles with the SUPERUSER attribute.")
            if (victim !in who && "pg_signal_backend" !in who) refuse("Only roles with privileges of the role whose ${if (terminate) "process is being terminated" else "query is being canceled"} or with privileges of the \"pg_signal_backend\" role may ${if (terminate) "terminate this process" else "cancel this query"}.")
        }
        if (s === this && !terminate) throw PgException("57014", "canceling statement due to user request")
        if (terminate) s.requestTerminate() else s.requestCancel()
        return true
    }

    /** Set by the server: drops the connection's named prepared statements (all of them when the name is null); false if the name is unknown. */
    internal @Volatile var statementDeallocator: ((String?) -> Boolean)? = null

    /** What `PREPARE name AS ...` keeps: the statement and its parameter types; it is analyzed again at every EXECUTE, so a schema change never leaves a stale plan. */
    internal class SqlPrepared(val query: S, val types: List<PgType>, val text: String, val at: Long, val columns: List<ColumnInfo>?)
    internal val sqlPrepared = LinkedHashMap<String, SqlPrepared>()

    // the implicit transaction a multi-statement query (or a run of protocol messages up to Sync) executes in
    private var implicit = false
    /** Starts the implicit transaction block, unless a transaction block is already open. */
    internal fun beginImplicit(multiStatementQuery: Boolean = false) { if (!explicit) { transaction(S.Transaction(S.Transaction.Kind.BEGIN)); implicit = true; implicitBlock = multiStatementQuery } }
    /** True while the implicit transaction is the block that a multi-statement simple query makes (PostgreSQL then allows DECLARE CURSOR and the like; for protocol messages up to a Sync it does not). */
    private var implicitBlock = false
    /** Ends the implicit block (if it is still the current one: an explicit BEGIN or COMMIT inside it ends its life): commits unless [commit] is false or a statement failed. */
    /** A function's `SET` clause for the length of a call: [value] null puts back a setting that was not there. */
    internal fun applyFunctionSetting(name: String, value: String?) {
        if (value == null) settings.remove(name) else settings[name] = (if (name == "timezone") value else Settings.find(name)?.let { Settings.normalize(it, value, settings[name]) } ?: value)
        if (name == "search_path") { pathCache = null; db.schemaGeneration.get() }
    }

    /** Inside BEGIN ... (not the implicit transaction of a single statement). */
    internal fun inTransactionBlock(): Boolean = explicit && !implicit

    internal fun endImplicit(commit: Boolean): PgException? {
        if (implicit && explicit) { implicit = false; explicit = false; val ok = commit && !failed; failed = false; try { finish(ok) } catch (e: PgException) { settleState(); return e } } else implicit = false
        settleState()
        return null
    }

    override fun notify(channel: String, payload: String) {
        Notifier.validate(channel, payload)
        val n = channel to payload
        if (pendingNotify.add(n)) undo += { pendingNotify.remove(n) }
    }
    private fun listen(channel: String) { Notifier.validate(channel, ""); if (listening.add(channel)) { listenDirty = true; undo += { listening.remove(channel) } } }
    private fun unlisten(channel: String?) {
        val was = if (channel == null) listening.toList() else listOf(channel).filter { it in listening }
        if (was.isEmpty()) return
        listenDirty = true; listening.removeAll(was.toSet()); undo += { listening.addAll(was) }
    }
    /** The channels `pg_listening_channels()` reports. */
    override fun listeningChannels(): List<String> = db.notifier.channelsOf(this).sorted()

    /** Set while waiting for an advisory lock. */
    @Volatile internal var advisoryWait: AdvisoryWait? = null
    /** Set while waiting for a table lock. */
    @Volatile internal var tableWait: TableWait? = null
    @Volatile internal var lastQuery: String = ""
    @Volatile internal var xactStartMicros: Long = 0
    @Volatile internal var queryStartMicros: Long = 0
    internal val transactionActive get() = xid != 0L && (explicit || activityState == "active")
    private fun settleState() { activityState = if (!explicit) "idle" else if (failed) "idle in transaction (aborted)" else "idle in transaction" }
    internal val mgr: TransactionManager get() = db.transactions
    private var tz: ZoneId = ZoneOffset.UTC
    override val session: Session get() = Session(tz)
    /** Set by the server from the startup message. */
    override var userName: String = "lethe"
    override var databaseName: String = "lethe"

    private val defaults = linkedMapOf("application_name" to "", "client_encoding" to "UTF8", "datestyle" to "ISO, MDY", "integer_datetimes" to "on", "intervalstyle" to "postgres",
        "search_path" to "\"\$user\", public", "server_encoding" to "UTF8", "standard_conforming_strings" to "on", "server_version" to engine.version.text, "transaction_isolation" to "read committed",
        "extra_float_digits" to "1", "lock_timeout" to "0", "statement_timeout" to "0", "idle_in_transaction_session_timeout" to "0", "is_superuser" to "on", "session_authorization" to "default",
        "client_min_messages" to "notice", "role" to "none", "default_transaction_isolation" to "read committed", "default_text_search_config" to "pg_catalog.english", "bytea_output" to "hex", "timezone" to "UTC", "max_identifier_length" to "63",
        "default_transaction_read_only" to "off", "transaction_read_only" to "off", "synchronous_commit" to "on", "check_function_bodies" to "on", "escape_string_warning" to "on", "row_security" to "on", "deadlock_timeout" to "1s", "max_index_keys" to "32", "max_function_args" to "100", "block_size" to "8192", "wal_level" to "replica",
        "work_mem" to "4MB", "maintenance_work_mem" to "64MB", "shared_buffers" to "128MB", "effective_cache_size" to "4GB", "max_connections" to "100", "temp_buffers" to "8MB", "max_prepared_transactions" to "0",
        "max_locks_per_transaction" to "64", "max_worker_processes" to "8", "max_parallel_workers" to "8", "max_parallel_workers_per_gather" to "2", "max_wal_size" to "1GB", "min_wal_size" to "80MB", "wal_buffers" to "4MB",
        "log_min_messages" to "warning", "log_min_duration_statement" to "-1", "log_statement" to "none", "log_connections" to "off", "log_disconnections" to "off", "random_page_cost" to "4", "seq_page_cost" to "1",
        "cpu_tuple_cost" to "0.01", "cpu_index_tuple_cost" to "0.005", "cpu_operator_cost" to "0.0025", "default_statistics_target" to "100", "from_collapse_limit" to "8", "join_collapse_limit" to "8", "geqo" to "on",
        "constraint_exclusion" to "partition", "cursor_tuple_fraction" to "0.1", "array_nulls" to "on", "backslash_quote" to "safe_encoding", "quote_all_identifiers" to "off", "transform_null_equals" to "off",
        "timezone_abbreviations" to "Default", "fsync" to "on", "full_page_writes" to "on", "autovacuum" to "on", "checkpoint_timeout" to "5min", "hash_mem_multiplier" to "2", "jit" to "on", "xmlbinary" to "base64",
        "xmloption" to "content", "session_replication_role" to "origin", "default_toast_compression" to "pglz", "password_encryption" to "scram-sha-256", "max_stack_depth" to "2MB", "idle_session_timeout" to "0",
        "track_activities" to "on", "track_counts" to "on", "ssl" to "off", "synchronize_seqscans" to "on", "vacuum_cost_delay" to "0", "enable_seqscan" to "on", "enable_indexscan" to "on", "enable_indexonlyscan" to "on",
        "enable_bitmapscan" to "on", "enable_hashjoin" to "on", "enable_mergejoin" to "on", "enable_nestloop" to "on", "enable_sort" to "on", "enable_hashagg" to "on", "enable_material" to "on", "enable_partition_pruning" to "on",
        "server_version_num" to engine.version.num.toString(), "debug_print_parse" to "off", "debug_print_plan" to "off", "default_transaction_deferrable" to "off", "lc_messages" to "C", "lc_monetary" to "C", "lc_numeric" to "C", "lc_time" to "C")
    internal val settings: LinkedHashMap<String, String> = LinkedHashMap(defaults)

    private var xid: Long = 0
    /** The transaction's own ids: the top-level id first, then one per savepoint level. Every one of them counts as "this transaction" for visibility and locks. */
    private val family = ArrayList<Long>()
    private class Savepoint(val name: String, val familyIndex: Int, val undoIndex: Int)
    private val savepoints = ArrayList<Savepoint>()
    /** A duration setting in milliseconds (0 = off); accepts `500`, `500ms`, `2s`, `1min`, `1h`, `1d` like Postgres's time-valued settings. */
    private fun durationSetting(name: String): Long {
        val v = settings[name]?.trim()?.lowercase() ?: return 0
        val m = Regex("^(\\d+)\\s*(ms|s|min|h|d)?$").matchEntire(v) ?: return 0
        val n = m.groupValues[1].toLong()
        return when (m.groupValues[2]) { "s" -> n * 1000; "min" -> n * 60_000; "h" -> n * 3_600_000; "d" -> n * 86_400_000; else -> n }
    }

    /** `lock_timeout` in milliseconds (0 = wait forever). */
    internal val lockTimeoutMs: Long get() = durationSetting("lock_timeout")
    /** `deadlock_timeout` in milliseconds: how long a wait lasts before the session looks for a deadlock (at least 1). */
    internal val deadlockTimeoutMs: Long get() = maxOf(1L, durationSetting("deadlock_timeout"))

    /**
     * Looks for a cycle of waiting transactions that includes this session (nodes are top-level transactions; each session waits for at most one).
     * Postgres does this once per wait, after `deadlock_timeout`, so the session that completes a cycle is the one that finds it and becomes the victim.
     */
    internal fun checkDeadlock(): Unit = synchronized(db.deadlockMonitor) {
        val byTop = db.sessions.values.filter { it.topXid != 0L }.associateBy { it.topXid }
        val byPid = db.sessions
        // a session waits either for a transaction (row waits) or for the holders of an advisory lock
        fun waitsFor(s: EngineSession): List<EngineSession> =
            if (s.waitingForXid != 0L) listOfNotNull(byTop[s.waitingForXid]) else (s.advisoryWait?.holders ?: s.tableWait?.holders).orEmpty().mapNotNull { byPid[it] }
        val path = ArrayList<EngineSession>()
        fun dfs(cur: EngineSession): Boolean {
            path += cur
            for (n in waitsFor(cur)) { if (n === this) return true; if (n !in path && dfs(n)) return true }
            path.removeAt(path.size - 1); return false
        }
        if (!dfs(this)) return
        val detail = path.joinToString("\n") { p -> val next = waitsFor(p).firstOrNull(); "Process ${p.pid} waits for ShareLock on ${if (p.waitingForXid != 0L) "transaction ${p.waitingForXid}" else "advisory lock"}; blocked by process ${next?.pid ?: 0}." }
        waitingForXid = 0; advisoryWait = null; tableWait = null              // the victim leaves the wait graph at once, before anyone else checks
        throw PgException("40P01", "deadlock detected").withDetail(detail).also { it.hint = "See server log for query details." }
    }

    /** Waits for [xid] to end (a row write wait); gives up with 55P03 after `lock_timeout`, and checks for a deadlock once after `deadlock_timeout`. */
    internal fun waitFor(xid: Long, timeoutMs: Long = lockTimeoutMs) {
        waitingForXid = mgr.top(xid)
        val start = System.nanoTime(); var checked = false
        try {
            while (true) {
                val elapsed = (System.nanoTime() - start) / 1_000_000
                val left = if (timeoutMs > 0) timeoutMs - elapsed else Long.MAX_VALUE
                if (left <= 0) throw PgException("55P03", "canceling statement due to lock timeout")
                if (mgr.awaitEnd(xid, minOf(left, 50)) { cancelRequested || terminateRequested }) { checkCancel(); return }       // short slices so a cancel or statement_timeout is noticed
                checkCancel()
                if (!checked && (System.nanoTime() - start) / 1_000_000 >= deadlockTimeoutMs) { checked = true; checkDeadlock() }
            }
        } finally { waitingForXid = 0 }
    }

    /** Records (for `pg_locks`) which transaction this session is waiting for while it queues; 0 clears it. */
    internal fun markWaiting(xid: Long) { waitingForXid = if (xid == 0L) 0 else mgr.top(xid) }

    internal fun isOwn(x: Long) = x != 0L && x in family
    internal val topXid get() = family.firstOrNull() ?: xid
    private var explicit = false
    private var failed = false
    private var txStart = 0L
    internal val undo = ArrayList<() -> Unit>()
    /** Large object descriptors opened in this transaction (lo_open), and the last object whose bytes were saved for rollback. */
    internal val loDescriptors = HashMap<Int, LoDescriptor>()
    internal var loLastSaved: LargeObject? = null; internal var loLastSavedUndoSize = -1
    private val lastSeq = HashMap<String, Long>()
    private var lastNextval: Long? = null
    override fun lastval(): Long = lastNextval ?: throw PgException("55000", "lastval is not yet defined in this session")
    internal val currentXid get() = xid

    internal val ddl = Ddl(this); internal val foreignData = ForeignData(this); internal val statistics = ExtendedStatistics(this); internal val collations = UserCollations(this, ddl); internal val operators = UserOperators(this); internal val casts = UserCasts(this); internal val tsConfigs = UserTsConfigs(this); internal val domains = Domains(this, ddl); internal val cursors = Cursors(this); private val copy = CopyCommands(this); internal val extras = Extras(this, ddl); internal val grants = Grants(this, extras); internal val enforce = Enforcement(this); internal val rls = RowSecurity(this); internal val dml = Dml(this); internal val queries = Queries(this, dml)
    internal val foreignTables = ForeignTables(this)
    internal val publications = Publications(this)

    /** `I` idle, `T` in a transaction block, `E` in a failed one (the pgwire ReadyForQuery status). */
    internal val transactionStatus: Char get() = if (!explicit) 'I' else if (failed) 'E' else 'T'
    internal val inTransaction get() = explicit

    /** What `RESET` restores for [name]: Lethe's own default, else null (the registry's default applies). */
    internal fun defaultOf(name: String): String? = defaults[name]

    internal fun settingsSnapshot(): Map<String, String> = LinkedHashMap(settings).also { m ->
        for ((k, d) in Settings.all) m.putIfAbsent(k, Settings.bootValue(d))
        m.putIfAbsent("server_version_num", engine.version.num.toString())
    }

    /** Parameters with their own handling in `SET` (they change more than a stored value). */
    private val specialSettings = setOf("timezone", "role", "session_authorization", "search_path", "default_transaction_isolation", "default_transaction_read_only", "transaction_read_only", "default_text_search_config")

    /** The value `SET`, `RESET` and `set_config` store for a generic parameter, after the registry checked it; null when the registry does not know the name. */
    private fun checkedValue(name: String, raw: String, system: Boolean = false): String? {
        val def = Settings.find(name) ?: return null
        if (!system || def.context == "internal") Settings.refusal(def)?.let { throw PgException("55P02", it) }
        enforce.requireSettable(def.name, def.context, system)
        return Settings.normalize(def, raw, settings[name])
    }

    /** What `RESET` restores for parameters set when the connection started (the client's startup values, `ALTER ROLE/DATABASE ... SET`, `ALTER SYSTEM`). */
    private val resetValues = HashMap<String, String>()

    /** Applies what the connection starts with, in the server's order: `ALTER SYSTEM` values, then database and role defaults, then the client's startup parameters. */
    internal fun applyStartup(params: Map<String, String>) {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(db.liveConf)
        for (k in listOf(Pair("", ""), Pair("", databaseName), Pair(userName, ""), Pair(userName, databaseName))) db.settingDefaults[k]?.let { merged.putAll(it) }
        for ((k, v) in params) { val n = k.lowercase(); if (n !in setOf("user", "database", "replication", "options") && (Settings.find(n) != null || n in defaults || n.contains('.'))) merged[n] = v }
        for ((n, v) in merged) runCatching {
            if (n == "timezone") setTimeZone(v) else if (n in specialSettings || n.contains('.')) settings[n] = v else settings[n] = Settings.find(n)?.let { Settings.normalize(it, v, settings[n]) } ?: v
            resetValues[n] = settings[n]!!
        }
    }

    private fun alterSetting(st: S.AlterSetting): Result {
        val name: String?; val value: String?
        when (val a = st.action) {
            is S.SetVariable -> { name = a.name.lowercase(); val raw = a.values.joinToString(", ")
                value = if (name in specialSettings || name.contains('.')) raw else checkedValue(name, raw, st.scope == "SYSTEM") ?: if (name in defaults) raw else throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"${a.name}\"") }
            is S.ResetVariable -> { name = a.name?.lowercase(); value = null; if (name != null && Settings.find(name) == null && name !in defaults && !name.contains('.')) throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"$name\"") }
            else -> error("not a setting change")
        }
        if (st.scope == "ROLE" && st.role != null && st.role != userName && st.role != "postgres" && !extras.isRole(st.role!!)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"${st.role}\" does not exist")
        if (st.scope == "SYSTEM" && name == null && enforce.active()) throw PgException("42501", "permission denied to perform ALTER SYSTEM RESET ALL")
        val map: MutableMap<String, String> = if (st.scope == "SYSTEM") db.autoConf else db.settingDefaults.getOrPut(Pair(st.role ?: "", st.database ?: "")) { LinkedHashMap() }
        if (name == null) map.clear() else if (value == null) map.remove(name) else map[name] = value
        if (map.isEmpty() && st.scope != "SYSTEM") db.settingDefaults.remove(Pair(st.role ?: "", st.database ?: ""))
        return Result.Command(if (st.scope == "ROLE") "ALTER ROLE" else if (st.scope == "DATABASE") "ALTER DATABASE" else "ALTER SYSTEM")
    }

    /** `pg_reload_conf()`: the `ALTER SYSTEM` values become the defaults of sessions that start afterwards. */
    internal fun reloadConf(): Boolean { db.liveConf.clear(); db.liveConf.putAll(db.autoConf); return true }
    internal fun schemaNames(): List<String> = db.schemaNames()

    internal fun setTimeZone(name: String) { tz = parseZone(name); settings["timezone"] = name }
    private fun parseZone(name: String): ZoneId = try {
        if (name.equals("utc", true) || name.equals("gmt", true)) ZoneOffset.UTC else ZoneId.of(ZoneId.getAvailableZoneIds().firstOrNull { it.equals(name, true) } ?: name)
    } catch (e: Exception) { throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid value for parameter \"TimeZone\": \"$name\"") }

    // ---- EvalEnv --------------------------------------------------------------------------------------------------------------------
    override fun now(): PgTimestamp = PgTimestamp(txStart)
    override fun statementTime(): PgTimestamp = PgTimestamp(queryStartMicros.takeIf { it != 0L } ?: txStart)
    override fun clockTime(): PgTimestamp = PgTimestamp(engine.nowMicros())
    override fun querySnapshot(): Snapshot = snapshot()
    private fun seq(name: String): Sequence {
        val parts = QualifiedNames.parse(name)
        val n = parts.last()
        if (parts.size >= 2) return db.sequence(schemaFor(parts[parts.size - 2]), n) ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$name\" does not exist")
        return relationPath().firstNotNullOfOrNull { db.sequence(it, n) } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$name\" does not exist")
    }
    override fun nextval(sequence: String): Long { val s = seq(sequence); enforce.requireSequence(s, s.name, 'U', 'w'); checkWritableSeq("nextval()", sequence); return s.next().also { lastSeq[s.name] = it; lastNextval = it } }
    private fun checkWritableSeq(what: String, name: String) { if (readOnlyNow()) { val parts = QualifiedNames.parse(name); val sch = if (parts.size >= 2) schemaFor(parts[parts.size - 2]) else relationPath().firstOrNull { db.sequence(it, parts.last()) != null }; if (sch == null || !isTempSchema(sch)) checkWritable(what) } }
    override fun currval(sequence: String): Long { val s = seq(sequence); enforce.requireSequence(s, s.name, 'U', 'r'); return lastSeq[s.name] ?: throw PgException("55000", "currval of sequence \"${s.name}\" is not yet defined in this session") }
    override fun setval(sequence: String, value: Long): Long { checkWritableSeq("setval()", sequence); seq(sequence).also { enforce.requireSequence(it, it.name, 'w') }.set(value); return value }
    override fun setval(sequence: String, value: Long, isCalled: Boolean): Long { checkWritableSeq("setval()", sequence); seq(sequence).also { enforce.requireSequence(it, it.name, 'w') }.set(value, isCalled); return value }
    override fun setConfig(name: String, value: String, local: Boolean): String {
        val n = name.lowercase()
        val stored = if (n in specialSettings || n.contains('.')) value else checkedValue(n, value) ?: if (n in defaults) value else throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"$name\"")
        rememberSettings(); if (local) saveLocal(n) else sessionSet(n); if (n == "timezone") setTimeZone(value) else settings[n] = stored; return stored
    }
    /** Set while a statement is analysed: its text names a system column (`ctid`, `tableoid`, `xmin`, `xmax`, `cmin`, `cmax`). */
    @Volatile internal var usesSystemColumns = false
    private val SYSTEM_COLUMN_WORDS = Regex("\\b(ctid|tableoid|xmin|xmax|cmin|cmax)\\b", RegexOption.IGNORE_CASE)

    /** A deferrable transaction waits for the serializable read/write transactions running now to finish, and starts over if one of them committed in a way that makes a snapshot taken now unsafe; then it runs untracked. */
    private fun waitForSafeSnapshot() {
        try {
            safeSnapshotWait = true
            while (true) {
                // the snapshot is taken now; the transaction then waits for the read/write transactions that were running at that moment, and keeps this snapshot if they leave it safe
                val snap = mgr.snapshot(family)
                val watched = db.ssi.activeReadWrite(pid)
                while (watched.any { db.ssi.isActive(it) }) { checkCancel(); Thread.sleep(5) }
                if (db.ssi.safeAfter(watched)) { rrBase = snap; txPin = pinnedHorizon; break }
            }
        } finally { safeSnapshotWait = false }
        ssiSafe = true
    }

    /** A serializable transaction takes its predicate locks for what [stmt] reads (ADR 0017: by the planner's access path). */
    /** The parameter values of the statement whose reads SSI is recording: its qualifiers are evaluated with them. */
    internal var ssiParams: Array<Any?> = emptyArray()
    internal fun ssiRead(stmt: S, params: List<Any?> = emptyList()) { if (!serializable || ssiSafe) return; ssiParams = params.toTypedArray(); try { db.ssi.readStatement(this, ssiTx(), stmt) } finally { ssiParams = emptyArray() } }
    internal fun ssiTx(): Ssi.SXact = db.ssi.begin(pid, topXid, txReadOnly)
    /** A serializable transaction writes: [old] is the row version it deletes or replaces, [new] the one it adds (null for a delete). */
    internal fun ssiWrite(t: Table, old: com.sunbeamforce.lethe.engine.storage.RowVersion?, new: com.sunbeamforce.lethe.engine.storage.RowVersion?) {
        if (!serializable) return
        val rel = db.oidOf(t); val x = ssiTx()
        // the old version is what is changed; a new row (or a new version whose indexed columns changed) is also put into every index, on the leaf page its key belongs to
        val indexed = new != null && (old == null || old.page != new.page || t.data.indexedChanged?.invoke(old.values, new.values) != false)          // a same-page update that changes no indexed column (HOT) adds no index entries
        val pages = if (indexed) db.ssi.insertPages(t, new!!.values, snapshot()) else emptyList()
        if (System.getProperty("lethe.ssi.debug") != null) System.err.println("SSI write pid=$pid old=${old?.page}/${old?.item} new=${new?.page}/${new?.item} indexed=$indexed pages=$pages")
        if (old != null) db.ssi.writeConflictIn(x, rel, maxOf(old.page, 0), old.item, pages)
        else if (new != null) db.ssi.writeConflictIn(x, rel, maxOf(new.page, 0), 0, pages)
    }

    /** Table locks are on unless `-Dlethe.tableLocks=off` (the behaviour before M7: no table-level conflicts). */
    private val tableLocksOn = System.getProperty("lethe.tableLocks") != "off"

    /** Takes [mode] on the table or view named [n] until the end of the transaction; names that are not a table or view (CTEs, catalogs, functions) are skipped. */
    internal fun lockRelation(n: QName, mode: LockMode, nowait: Boolean = false, indexes: Boolean = false, indexMode: LockMode? = null) {
        if (!tableLocksOn) return
        val rel = runCatching { relationOf(n) }.getOrNull()?.takeIf { it is Table || it is View } ?: return
        lockRelationObject(rel, n.name, mode, nowait, indexes, HashSet(), indexMode ?: mode)
    }

    /** A view is locked and so is everything it reads (PostgreSQL locks the expanded query); a partitioned table locks its partitions the same way. */
    private fun lockRelationObject(rel: Relation, name: String, mode: LockMode, nowait: Boolean, indexes: Boolean, done: MutableSet<Relation>, indexMode: LockMode = mode) {
        if (!done.add(rel)) return
        if (!db.tableLocks.acquire(this, db.oidOf(rel), mode, xid, wait = !nowait)) throw PgException("55P03", "could not obtain lock on relation \"$name\"")
        when (rel) {
            is Table -> {
                if (indexes) db.tableLocks.noteIndexLocks(pid, xid, Catalogs.indexOidsOf(this, rel), indexMode)
                rel.partitions.forEach { lockRelationObject(it.table, it.table.name, mode, nowait, indexes, done, indexMode) }
            }
            is View -> rel.dependsOn.forEach { d -> if (d is Table || d is View) lockRelationObject(d, d.name, if (mode == LockMode.ROW_EXCLUSIVE) mode else LockMode.ACCESS_SHARE.takeIf { mode.ordinal <= LockMode.ROW_SHARE.ordinal } ?: mode, nowait, indexes, done, indexMode) }
            else -> {}
        }
    }

    /** The table locks of DDL (the table in docs/compat/m7-oracle-facts.md): most `ALTER TABLE` forms and `DROP`/`TRUNCATE` take `ACCESS EXCLUSIVE`, a few take less. */
    internal fun lockDdlTables(stmt: S) {
        if (!tableLocksOn) return
        when (stmt) {
            is S.DropTable -> stmt.names.forEach { lockRelation(it, LockMode.ACCESS_EXCLUSIVE) }
            is S.Truncate -> stmt.tables.forEach { lockRelation(it, LockMode.ACCESS_EXCLUSIVE, indexes = true) }
            is S.RenameAny -> if (stmt.kind == "TABLE" || stmt.kind == "VIEW" || stmt.kind == "MATERIALIZED VIEW") lockRelation(stmt.name, LockMode.ACCESS_EXCLUSIVE)
            is S.RenameRelation -> if (!stmt.sequence) lockRelation(stmt.name, LockMode.ACCESS_EXCLUSIVE)
            is S.SetSchema -> if (stmt.kind == "TABLE") lockRelation(stmt.name, LockMode.ACCESS_EXCLUSIVE)
            is S.AlterOwner -> if (stmt.kind == "TABLE") lockRelation(stmt.name, LockMode.ACCESS_EXCLUSIVE)
            is S.Comment -> if (stmt.objectType == "OBJECT_TABLE" && stmt.names.isNotEmpty()) lockRelation(QName(stmt.names.dropLast(1).lastOrNull(), stmt.names.last()), LockMode.SHARE_UPDATE_EXCLUSIVE)
            is S.Maintenance -> stmt.tables.forEach { lockRelation(it, LockMode.SHARE_UPDATE_EXCLUSIVE, indexes = !stmt.vacuum, indexMode = LockMode.ACCESS_SHARE) }
            is S.RefreshMatView -> lockRelation(stmt.name, LockMode.ACCESS_EXCLUSIVE)
            is S.Utility -> when (stmt.kind) {
                "REINDEX TABLE" -> stmt.tables.forEach { lockRelation(it, LockMode.SHARE, indexes = true, indexMode = LockMode.ACCESS_EXCLUSIVE) }
                "CLUSTER" -> if (stmt.name != null || stmt.tables.isNotEmpty()) stmt.tables.forEach { lockRelation(it, LockMode.ACCESS_EXCLUSIVE, indexes = true) }
            }
            is S.CreateIndex -> lockRelation(stmt.table, LockMode.SHARE)
            is S.CreateTrigger -> lockRelation(stmt.table, LockMode.SHARE_ROW_EXCLUSIVE)
            is S.AlterTable -> {
                var mode = LockMode.SHARE_UPDATE_EXCLUSIVE; var strongest = false
                val extra = ArrayList<Pair<QName, LockMode>>()
                for (c in stmt.commands) {
                    val m = when (c) {
                        is S.AlterCommand.AddConstraint -> (c.constraint as? S.TableConstraint.ForeignKey)?.let { extra += it.refTable to LockMode.SHARE_ROW_EXCLUSIVE; LockMode.SHARE_ROW_EXCLUSIVE } ?: LockMode.ACCESS_EXCLUSIVE
                        is S.AlterCommand.TriggerState -> LockMode.SHARE_ROW_EXCLUSIVE
                        is S.AlterCommand.Ignored, is S.AlterCommand.ClusterOn -> LockMode.SHARE_UPDATE_EXCLUSIVE
                        else -> LockMode.ACCESS_EXCLUSIVE
                    }
                    if (!strongest || m.ordinal > mode.ordinal) { mode = m; strongest = true }
                }
                lockRelation(stmt.table, mode); extra.forEach { lockRelation(it.first, it.second) }
            }
            else -> {}
        }
    }

    /** One table lock a statement takes: the relation name, the mode, and whether the table's indexes are listed too. */
    internal class LockStep(val name: QName, val mode: LockMode, val indexes: Boolean)

    /** The table locks a statement takes before it runs (PostgreSQL takes them at parse time): reads `ACCESS SHARE`, `FOR UPDATE/SHARE` `ROW SHARE`, the written table `ROW EXCLUSIVE`. Worked out once per statement. */
    internal fun lockPlanOf(stmt: S): List<LockStep> {
        if (!tableLocksOn) return emptyList()
        val target: QName? = when (stmt) { is S.Insert -> stmt.table; is S.Update -> stmt.table.name; is S.Delete -> stmt.table.name; is S.Merge -> stmt.table.name; else -> null }
        if (stmt !is S.Select && target == null) return emptyList()
        val rowLocks = stmt is S.Select && stmt.locking.isNotEmpty()
        val seen = LinkedHashMap<QName, LockMode>()
        fun want(n: QName, m: LockMode) { val old = seen[n]; if (old == null || m.ordinal > old.ordinal) seen[n] = m }
        AstWalk.visit(stmt) { node, _ -> if (node is com.sunbeamforce.lethe.sql.TableRef && node.name != target) want(node.name, if (rowLocks) LockMode.ROW_SHARE else LockMode.ACCESS_SHARE) }
        if (target != null) want(target, LockMode.ROW_EXCLUSIVE)
        return seen.map { (n, m) -> LockStep(n, m, stmt is S.Select || stmt is S.Update || stmt is S.Delete || stmt is S.Merge) }
    }

    internal fun applyLockPlan(plan: List<LockStep>) { for (s in plan) lockRelation(s.name, s.mode, indexes = s.indexes) }

    override fun advisoryLock(key: AdvisoryKey, shared: Boolean, xact: Boolean, wait: Boolean): Boolean = db.advisory.acquire(this, key, shared, if (xact) xid else 0L, wait)
    override fun advisoryUnlock(key: AdvisoryKey, shared: Boolean): Boolean = db.advisory.release(pid, key, shared)
    override fun advisoryUnlockAll() = db.advisory.releaseAllSessionLevel(pid)
    override fun serialSequence(table: String, column: String): String? {
        val parts = QualifiedNames.parse(table)
        val t = (if (parts.size >= 2) db.table(schemaFor(parts[parts.size - 2]), parts.last()) else relationPath().firstNotNullOfOrNull { db.table(it, parts.last()) }) ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$table\" does not exist")
        val c = t.columns.firstOrNull { it.name == column } ?: throw PgException(SqlState.UNDEFINED_COLUMN, "column \"$column\" of relation \"${t.name}\" does not exist")
        val d = c.default as? com.sunbeamforce.lethe.sql.Expr.Call ?: return null
        val text = if (d.name.name == "nextval") (d.args.firstOrNull() as? com.sunbeamforce.lethe.sql.Expr.Const)?.text else null
        return text?.takeIf { x -> t.ownedSequences.any { it.name == QualifiedNames.parse(x).last() } }?.let { x -> tempSchema?.let { own -> if (x.startsWith("$own.")) "pg_temp." + x.removePrefix("$own.") else x } ?: x }          // a column that merely copied the default (LIKE) does not own the sequence
    }

    // ---- public API -----------------------------------------------------------------------------------------------------------------

    /** Simple query protocol: runs every statement of [sql] and returns their results. Stops at the first error. */
    internal fun execute(sql: String): List<Result> { val out = ArrayList<Result>(); execute(sql) { out += it }; return out }

    /** Like [execute] but hands each result to [onResult] as soon as its statement finishes, so a later error does not lose earlier results. */
    internal fun execute(sql: String, onResult: (Result) -> Unit) {
        enter()
        ClientShims.match(sql)?.let { onResult(execute(it, emptyList())); return }
        lastQuery = sql
        val stmts = parse(sql)
        val own = stmts.size > 1 && !explicit                     // several statements in one query run as one transaction: all or nothing
        try {
            for (stmt in stmts) {
                if (own && !explicit) beginImplicit(true)           // a COMMIT inside ended the block; the next statement starts a new one
                onResult(execute(bindStatement(stmt, Analyzer(session), sql), emptyList()))
            }
        } catch (e: Throwable) { val converted = crashSafe(e); try { if (own) endImplicit(false) } catch (again: StackOverflowError) { if (converted !is PgException) throw again }; throw converted }
        if (own) endImplicit(true)?.let { throw it }
    }

    /** A COPY FROM STDIN ended in an error on the wire (the client sent CopyFail or went wrong): inside a transaction block that aborts the transaction, as any failed statement does. */
    internal fun copyAborted() { if (explicit && !failed) abortCurrentLevel() }

    /** Finishes a COPY FROM STDIN with the data the client sent: the rows go in as one statement (in the open transaction, or on their own). */
    internal fun completeCopyIn(c: Result.CopyIn, data: ByteArray): Result {
        enter()
        return guarded { val n = c.consume(data); Result.Command("COPY $n", n) }
    }

    /** Extended protocol: parse and analyze one statement. */
    internal fun prepare(sql: String, parameterTypes: List<PgType?> = emptyList()): Prepared {
        enter()
        ClientShims.match(sql)?.let { return it }
        val stmts = parse(sql)
        if (stmts.size > 1) throw PgException(SqlState.SYNTAX_ERROR, "cannot insert multiple commands into a prepared statement")
        val stmt = stmts.singleOrNull() ?: return Prepared(sql, emptyList(), null, true) { Result.Command("EMPTY") }
        val analyzer = Analyzer(session, HashMap<Int, PgType>().also { m -> parameterTypes.forEachIndexed { i, t -> if (t != null && t !== UnknownType) m[i + 1] = t } })
        return bindStatement(stmt, analyzer, sql)
    }

    /** Runs a schema-changing statement and records that the schema changed, so prepared statements are analyzed again. */
    private inline fun <T> schemaChanged(f: () -> T): T = try { f() } finally { db.schemaGeneration.incrementAndGet() }

    /**
     * A statement prepared before a schema change is analyzed again, as Postgres does: it fails like a new statement would if its tables are gone, and a statement
     * returning rows fails with 0A000 if the result columns are no longer the ones the client was told about.
     */
    private fun revalidate(p: Prepared) {
        val fresh = prepare(p.sql, p.paramTypes)
        val old = p.columns; val now = fresh.columns
        p.run = fresh.run; p.generation = fresh.generation          // the statement is up to date either way; the next execution (a client's retry) uses the new result type
        p.columns = now
        if (old != null && (now == null || old.size != now.size || old.indices.any { old[it].name != now[it].name || old[it].type.oid != now[it].type.oid }))
            throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cached plan must not change result type").also { it.routine = "RevalidateCachedQuery" }
    }

    internal fun execute(p: Prepared, params: List<Any?>): Result {
        enter()
        activityState = "active"; if (p.sql.isNotEmpty()) lastQuery = p.sql; queryStartMicros = engine.nowMicros()
        mgr.pin { pinnedHorizon = if (txPin != 0L) txPin else it }
        cancelRequested = false
        statementDeadline = durationSetting("statement_timeout").let { if (it > 0) System.nanoTime() + it * 1_000_000 else 0L }
        try { return if (p.control) p.run(params) else guarded { db.faults.check(p.sql); if (p.generation >= 0 && p.generation != db.schemaGeneration.get()) revalidate(p); p.run(params) } } finally { pinnedHorizon = txPin; settleState() }
    }

    private fun parserResourceError(e: com.sunbeamforce.lethe.sql.ParserResourceException): PgException = when (e.kind) {
        com.sunbeamforce.lethe.sql.ParserResourceException.Kind.INTERRUPTED -> PgException("57014", "canceling statement due to user request")
        com.sunbeamforce.lethe.sql.ParserResourceException.Kind.STACK_DEPTH -> PgException("54001", "stack depth limit exceeded").also { it.hint = "Increase the platform's stack depth limit, or simplify the statement." }
        com.sunbeamforce.lethe.sql.ParserResourceException.Kind.OUT_OF_RESOURCES -> PgException("53200", e.message ?: "the SQL parser ran out of resources")
    }

    private fun parse(sql: String): List<S> = try {
        when (val r = AstBuilder.parse(sql, engine.version.parserMajor)) {
            is ParseOutcome.Ok -> r.value
            is ParseOutcome.Failure -> throw PgException(if (r.failure.message.startsWith("only string constants are supported in JSON_TABLE")) "0A000" else if (Regex("^role name \".*\" is reserved$|cannot be used as a role name here$").containsMatchIn(r.failure.message)) "42939" else if (Regex("^frame (starting from|start|end)\\b").containsMatchIn(r.failure.message)) "42P20" else SqlState.SYNTAX_ERROR, r.failure.message).also { it.position = r.failure.cursorPosition }
        }
    } catch (e: InvalidSyntax) { throw PgException(SqlState.SYNTAX_ERROR, e.message ?: "syntax error").also { it.position = e.position }
    } catch (e: UnsupportedSyntax) { throw PgException(SqlState.FEATURE_NOT_SUPPORTED, e.message ?: "unsupported syntax").also { it.position = e.position } }
    catch (e: com.sunbeamforce.lethe.sql.SemanticError) { throw PgException(e.sqlState, e.message ?: "invalid statement").also { it.position = e.position } }
    catch (e: com.sunbeamforce.lethe.sql.ParserResourceException) { throw parserResourceError(e) }

    /** Runs [body] inside the session's transaction rules: autocommit wraps it in its own transaction; an error aborts it. */
    /** One key of an index as `pg_get_indexdef` prints it: a column name, or an expression (text-like columns get the `(col)::text` cast Postgres shows). */
    private fun keyText(t: Table, e: com.sunbeamforce.lethe.sql.Expr): String = when (e) {
        is com.sunbeamforce.lethe.sql.Expr.ColumnRef -> e.name
        is com.sunbeamforce.lethe.sql.Expr.Call -> e.name.name + "(" + e.args.joinToString(", ") { a ->
            if (a is com.sunbeamforce.lethe.sql.Expr.ColumnRef && t.columns.firstOrNull { it.name == a.name }?.type.let { ty -> ty is VarcharType || ty is CharType }) "(${a.name})::text" else keyText(t, a) } + ")"
        else -> Deparse.expr(e)
    }

    /** One key of a unique index as the "Key (...)" detail of a violation prints it: `lower(name)`, `lower(v::text)` for varchar, other expressions in parentheses. */
    internal fun keyDetail(t: Table, e: com.sunbeamforce.lethe.sql.Expr): String = keyText(t, e).replace(Regex("\\((\\w+)\\)::text"), "$1::text")

    internal fun indexDefinition(oid: Long, column: Int = 0, pretty: Boolean = false): String? {
        for (t in db.allTables()) {
            val c = t.constraints.firstOrNull { db.oidOf(it) == oid }
            if (c != null) {
                val keys = c.columns.takeIf { c.keyExprs == null }?.map { t.columns[it].name } ?: c.keyExprs!!.map { keyText(t, it) }
                if (column > 0) return keys.getOrNull(column - 1)
                return "CREATE UNIQUE INDEX ${c.name} ON ${t.schema}.${t.name} USING btree (${keys.joinToString(", ")})" + (c.where?.let { w -> " WHERE " + (ViewDeparser(this, pretty).forRelation(t, w) ?: Deparse.expr(w)) } ?: "")
            }
            t.exclusions.firstOrNull { db.oidOf(Pair(it, "index")) == oid }?.let { ex ->
                if (column > 0) return ex.elements.getOrNull(column - 1)?.display
                return "CREATE INDEX ${ex.name} ON ${t.schema}.${t.name} USING ${ex.method} (${ex.elements.joinToString(", ") { it.display }})"
            }
            for ((n, cols) in t.plainIndexes) if (db.oidOf(t.plainIndexes.entries.first { it.key == n }) == oid) {
                val def = t.plainDefs[n]
                if (def != null) {
                    val keys = def.first.map { keyText(t, it) }
                    if (column > 0) return keys.getOrNull(column - 1)
                    return "CREATE INDEX $n ON ${t.schema}.${t.name} USING btree (${keys.joinToString(", ")})" + (def.second?.let { w -> " WHERE " + (ViewDeparser(this, pretty).forRelation(t, w) ?: Deparse.expr(w)) } ?: "")
                }
                if (column > 0) return cols.getOrNull(column - 1)?.let { t.columns[it].name }
                return "CREATE INDEX $n ON ${t.schema}.${t.name} USING btree (${cols.joinToString(", ") { t.columns[it].name }})"
            }
        }
        return Catalogs.catalogIndexDefinition(oid, column)
    }

    private fun catalogMaps(relation: String): List<Map<String, Any?>> {
        val rel = Catalogs.relation("pg_catalog", relation) ?: return emptyList()
        val names = rel.columns.map { it.name }
        return rel.rows(this, querySnapshot()).map { r -> names.indices.associate { names[it] to r[it] } }
    }

    /** `pg_describe_object`: what the object is, as `\dx+` and the dependency messages say it ("function citext(boolean)", "cast from text to citext", ...). */
    internal fun describeObject(classoid: Long, objoid: Long, sub: Int): String? {
        fun typeName(oid: Any?) = if (oid == 0L) "NONE" else regName("regtype", oid as Long) ?: oid.toString()
        fun qualified(schemaOid: Any?, name: String, hiddenBy: Boolean = false) = (db.schemaNames().firstOrNull { Catalogs.namespaceOid(it) == schemaOid } ?: "pg_catalog").let { sc -> if ((sc in relationPath() || sc == "pg_catalog") && !hiddenBy) name else "$sc.$name" }
        fun row(rel: String) = catalogMaps(rel).firstOrNull { it["oid"] == objoid }
        fun function(r: Map<String, Any?>): String {
            val args = (r["proargtypes"] as? List<*>) ?: emptyList<Any?>()
            // another function of the same name and arguments in a schema that comes first on the search path hides this one, so it is written with its schema
            val order = listOf("pg_catalog") + relationPath()
            val rank = { schemaOid: Any? -> order.indexOfFirst { Catalogs.namespaceOid(it) == schemaOid }.let { if (it < 0) Int.MAX_VALUE else it } }
            val hidden = catalogMaps("pg_proc").any { o -> o["oid"] != r["oid"] && o["proname"] == r["proname"] && o["proargtypes"] == r["proargtypes"] && rank(o["pronamespace"]) < rank(r["pronamespace"]) }
            return qualified(r["pronamespace"], r["proname"] as String, hidden) + "(" + args.joinToString(",") { typeName(it) } + ")"
        }
        fun operator(r: Map<String, Any?>) = qualified(r["oprnamespace"], r["oprname"] as String) + "(" + typeName(r["oprleft"]) + "," + typeName(r["oprright"]) + ")"
        fun amName(oid: Any?) = catalogMaps("pg_am").firstOrNull { it["oid"] == oid }?.get("amname")
        fun family(oid: Any?) = catalogMaps("pg_opfamily").firstOrNull { it["oid"] == oid }?.let { qualified(it["opfnamespace"], it["opfname"] as String) + " for access method " + amName(it["opfmethod"]) }
        return when (classoid) {
            1255L -> row("pg_proc")?.let { "function " + function(it) }
            1247L -> "type " + typeName(objoid)
            2605L -> row("pg_cast")?.let { "cast from " + typeName(it["castsource"]) + " to " + typeName(it["casttarget"]) }
            2617L -> row("pg_operator")?.let { "operator " + operator(it) }
            2616L -> row("pg_opclass")?.let { "operator class " + qualified(it["opcnamespace"], it["opcname"] as String) + " for access method " + amName(it["opcmethod"]) }
            2753L -> row("pg_opfamily")?.let { "operator family " + qualified(it["opfnamespace"], it["opfname"] as String) + " for access method " + amName(it["opfmethod"]) }
            2602L -> row("pg_amop")?.let { a -> catalogMaps("pg_operator").firstOrNull { it["oid"] == a["amopopr"] }?.let { o -> "operator ${a["amopstrategy"]} " + operator(o) + " of operator family " + family(a["amopfamily"]) } }
            2603L -> row("pg_amproc")?.let { a -> catalogMaps("pg_proc").firstOrNull { it["oid"] == a["amproc"] }?.let { p -> "function ${a["amprocnum"]} " + function(p) + " of operator family " + family(a["amprocfamily"]) } }
            2612L -> row("pg_language")?.let { "language " + it["lanname"] }
            3600L -> row("pg_ts_dict")?.let { "text search dictionary " + qualified(it["dictnamespace"], it["dictname"] as String) }
            3764L -> row("pg_ts_template")?.let { "text search template " + qualified(it["tmplnamespace"], it["tmplname"] as String) }
            3602L -> row("pg_ts_config")?.let { "text search configuration " + qualified(it["cfgnamespace"], it["cfgname"] as String) }
            3601L -> row("pg_ts_parser")?.let { "text search parser " + qualified(it["prsnamespace"], it["prsname"] as String) }
            3456L -> row("pg_collation")?.let { "collation " + qualified(it["collnamespace"], it["collname"] as String) }
            3079L -> row("pg_extension")?.let { "extension " + it["extname"] }
            2615L -> db.schemaNames().firstOrNull { Catalogs.namespaceOid(it) == objoid }?.let { "schema $it" }
            1259L -> row("pg_class")?.let { r ->
                val kind = when (r["relkind"]) { "r" -> "table"; "i" -> "index"; "S" -> "sequence"; "v" -> "view"; "m" -> "materialized view"; "c" -> "composite type"; "f" -> "foreign table"; "p" -> "table"; else -> "relation" }
                val name = qualified(r["relnamespace"], r["relname"] as String)
                if (sub > 0) catalogMaps("pg_attribute").firstOrNull { it["attrelid"] == objoid && (it["attnum"] as Number).toInt() == sub }?.let { "column ${it["attname"]} of $kind $name" } else "$kind $name"
            }
            else -> null
        }
    }

    /** `CREATE TRIGGER ...` for the trigger with this oid, as `pg_get_triggerdef` prints it (names qualified unless on the search path). */
    internal fun triggerDefinition(oid: Long, pretty: Boolean = false): String? {
        val d = (db.allTables().flatMap { it.triggers } + db.allViews().flatMap { it.triggers }).firstOrNull { db.oidOf(it) == oid } ?: return null
        val path = relationPath()
        fun name(schema: String, n: String) = if (schema in path) Library.quoteIdent(n) else Library.quoteIdent(schema) + "." + Library.quoteIdent(n)
        val cols = d.table.columns
        val events = listOf("INSERT", "DELETE", "UPDATE", "TRUNCATE").filter { it in d.events }.joinToString(" OR ") { e ->
            if (e == "UPDATE" && d.updateColumns != null) "UPDATE OF " + d.updateColumns.sorted().joinToString(", ") { Library.quoteIdent(cols[it].name) } else e }
        return (if (d.constraint) "CREATE CONSTRAINT TRIGGER " else "CREATE TRIGGER ") + Library.quoteIdent(d.name) + " " + (if (d.timing == "INSTEAD") "INSTEAD OF" else d.timing) + " " + events +
            " ON " + name(d.table.schema, d.table.name) + (if (d.constraint) (if (d.deferrable) " DEFERRABLE" else "") + (if (d.initiallyDeferred) " INITIALLY DEFERRED" else "") else "") +
            " FOR EACH " + (if (d.forEachRow) "ROW" else "STATEMENT") + (d.whenExpr?.let { w -> ViewDeparser(this, pretty).forTrigger(d.table, w) }?.let { " WHEN ($it)" } ?: d.whenText?.let { " WHEN ($it)" } ?: "") +
            " EXECUTE FUNCTION " + name(d.function.schema, d.function.name) + "(" + d.args.joinToString(", ") { "'" + it.replace("'", "''") + "'" } + ")"
    }

    internal fun constraintDefinition(oid: Long, pretty: Boolean = false): String? {
        for (t in db.allTables()) {
            for (c in t.constraints) if (db.oidOf(c) == oid) return (if (c.primary) "PRIMARY KEY" else "UNIQUE") + " (" + c.columns.joinToString(", ") { t.columns[it].name } + ")"
            for (fk in t.foreignKeys) if (db.oidOf(fk) == oid) return "FOREIGN KEY (${fk.columns.joinToString(", ") { t.columns[it].name }}) REFERENCES ${if (fk.refTable.schema in relationPath()) fk.refTable.name else fk.refTable.schema + "." + fk.refTable.name}(${fk.refColumns.joinToString(", ") { fk.refTable.columns[it].name }})" +
                (if (fk.onDelete != FkAction.NO_ACTION) " ON DELETE " + fk.onDelete.name.replace('_', ' ') else "") + (if (fk.onUpdate != FkAction.NO_ACTION) " ON UPDATE " + fk.onUpdate.name.replace('_', ' ') else "")
            for (ck in t.checks) if (db.oidOf(ck) == oid) return "CHECK (" + (ViewDeparser(this, pretty).forRelation(t, ck.expr) ?: Deparse.expr(ck.expr)) + ")"
            for (column in t.notNullNames.keys) if (db.oidOf(Pair(t, "not null $column")) == oid) return "NOT NULL " + Library.quoteIdent(column)
            for (ex in t.exclusions) if (db.oidOf(ex) == oid) return "EXCLUDE USING ${ex.method} (" + ex.elements.joinToString(", ") { it.display + " WITH " + it.op } + ")" +
                (ex.where?.let { " WHERE (" + Deparse.expr(it) + ")" } ?: "") + (if (ex.deferrable) " DEFERRABLE" + (if (ex.initiallyDeferred) " INITIALLY DEFERRED" else "") else "")
        }
        for (d in db.allDomains()) for (ck in d.checks) if (db.oidOf(ck) == oid) return "CHECK (" + Deparse.expr(ck.expr).let { e -> if (pretty) e.removeSurrounding("(", ")") else e }.replace(Regex("\\bvalue\\b"), "VALUE") + ")"
        return null
    }

    internal fun relationOid(name: String): Long {
        val parts = QualifiedNames.parse(name)
        if (parts.size > 3 || (parts.size == 3 && parts[0] != databaseName)) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cross-database references are not implemented: $name")
        val schema = if (parts.size >= 2) parts[parts.size - 2] else null
        val n = parts.last()
        for (sch in if (schema != null) listOf(schemaFor(schema)) else relationPath()) {
            db.table(sch, n)?.let { return db.oidOf(it) }
            db.view(sch, n)?.let { return db.oidOf(it) }
            db.sequence(sch, n)?.let { return db.oidOf(it) }
        }
        for (t in db.allTables()) { t.constraints.firstOrNull { it.name == n }?.let { return db.oidOf(it) }; if (t.plainIndexes.containsKey(n)) return db.oidOf(t.plainIndexes.entries.first { it.key == n }) }
        Catalogs.relation(schema ?: "pg_catalog", n)?.let { return Catalogs.catalogRelationOid(n).takeIf { o -> o != 0L && (schema ?: "pg_catalog") == "pg_catalog" } ?: db.oidOf(it) }
        throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$name\" does not exist")
    }

    /** `'name'::regproc` or `'name(types)'::regprocedure` for a function made with CREATE FUNCTION: null when there is none (a built-in, or no such function). */
    private fun userFunction(kind: String, text: String): PgReg? {
        val open = text.indexOf('(')
        val namePart = (if (open >= 0) text.substring(0, open) else text).trim()
        val argTypes: List<PgType>? = if (kind == "regprocedure" && open >= 0) text.substring(open + 1, text.lastIndexOf(')').let { if (it < 0) text.length else it }).split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { resolveTypeName(it) ?: return null } else null
        val parts = QualifiedNames.parse(namePart)
        val schemas = if (parts.size >= 2) listOf(schemaFor(parts[parts.size - 2])) else relationPath()
        val candidates = schemas.flatMap { sc -> db.functionsNamed(sc, parts.last()) }.filter { f -> argTypes == null || f.inputParams.map { it.type.oid } == argTypes.map { it.oid } }
        if (candidates.isEmpty()) return null
        if (candidates.size > 1 && kind == "regproc") throw PgException("42725", "more than one function named \"${parts.last()}\"")
        val f = candidates.first()
        val shown = if (kind == "regprocedure") "${Library.quoteIdent(f.name)}(${f.inputParams.joinToString(",") { TypeSupport.display(it.type) }})" else Library.quoteIdent(f.name)
        return PgReg(db.oidOf(f), shown)
    }

    /** The `reg*` input functions: looks an object up by name and returns its oid with the name PostgreSQL prints. */
    /** `'name'::regproc` and `'name(types)'::regprocedure`: a function the user made, else a built-in one (the registry). Extension functions are not in the registry yet, so while an extension is installed an unknown name is accepted as before. */
    private fun procedureNamed(withArgs: Boolean, text: String): PgReg {
        val open = text.indexOf('(')
        val written = if (withArgs && open >= 0) text.substring(0, open).trim() else text.trim()
        val argTypes: List<Long>? = if (withArgs && open >= 0) text.substring(open + 1, text.lastIndexOf(')').takeIf { it > open } ?: text.length).split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { Catalogs.typeOidOf(resolveTypeName(it) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"$it\" does not exist")) } else null
        val parts = QualifiedNames.parse(written)
        val name = parts.last(); val schema = if (parts.size == 2) parts[0] else null
        val major = PostgresVersion.default.major
        fun oidsOf(f: UserFunction) = f.inputParams.map { Catalogs.typeOidOf(it.type) }
        val users = (if (schema != null) listOf(schemaFor(schema)) else relationPath()).flatMap { db.functionsNamed(it, name) }.filter { argTypes == null || oidsOf(it) == argTypes }
        val builtins = if (schema == null || schema == "pg_catalog") RegistryTypes.functionsNamed(major, name).filter { b -> argTypes == null || (b.text("proargtypes") ?: "").split(' ').filter { it.isNotEmpty() }.map { it.toLong() } == argTypes } else emptyList()
        val total = users.size + builtins.size
        if (total > 1 && !withArgs) throw PgException("42725", "more than one function named \"$name\"")
        users.firstOrNull()?.let { f -> return PgReg(db.oidOf(f), if (withArgs) name + "(" + f.inputParams.joinToString(",") { TypeSupport.display(it.type) } + ")" else name) }
        builtins.firstOrNull()?.let { b ->
            val shown = if (withArgs) name + "(" + (b.text("proargtypes") ?: "").split(' ').filter { it.isNotEmpty() }.joinToString(",") { RegistryTypes.typeName(major, it.toLong()) } + ")" else name
            return PgReg(b.oid, shown) }
        if (db.extensions.keys.any { it != "plpgsql" }) return PgReg(16384L + (text.hashCode().toLong() and 0xFFFFF), text.removePrefix("pg_catalog.").removePrefix("public."))
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function \"$text\" does not exist")
    }

    internal fun regObject(kind: String, text: String): PgReg = when (kind) {
        "regtype" -> {
            val t = try { resolveTypeName(text) } catch (e: PgException) { null }
            if (t != null) PgReg(Catalogs.typeOidOf(t), TypeSupport.display(t))
            else RegistryTypes.typeOidByName(PostgresVersion.default.major, text.trim())?.let { PgReg(it, RegistryTypes.typeName(PostgresVersion.default.major, it)) }          // `_int4`, `pg_node_tree`: a catalog name
                ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"$text\" does not exist")
        }
        "regproc", "regprocedure" -> procedureNamed(kind == "regprocedure", text)
        "regnamespace" -> {
            val n = text.removeSurrounding("\"")
            if (!(db.hasSchema(n) || n == "pg_catalog" || n == "information_schema")) throw PgException("3F000", "schema \"$n\" does not exist")
            PgReg(Catalogs.namespaceOid(n), text)
        }
        "regcollation" -> {
            val parts = QualifiedNames.parse(text)
            if (parts.size > 2 || (parts.size == 2 && parts[0] != "pg_catalog")) throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${parts.last()}\" for encoding \"UTF8\" does not exist")
            val oid = Collations.lookup(parts.last()) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${parts.last()}\" for encoding \"UTF8\" does not exist")
            PgReg(oid, Library.quoteIdent(parts.last()))
        }
        "regdictionary" -> {
            val parts = QualifiedNames.parse(text)
            val oid = (if (parts.size == 1 || (parts.size == 2 && parts[0] == "pg_catalog")) Dictionaries.lookup(parts.last()) else null) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "text search dictionary \"${text}\" does not exist")
            PgReg(oid, Library.quoteIdent(parts.last()))
        }
        "regrole" -> {
            val n = text.removeSurrounding("\"")
            val oid = when { n == userName || n == "postgres" -> 10L; n in db.roles -> db.roleOid(n); else -> throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$n\" does not exist") }
            PgReg(oid, text)
        }
        else -> {
            // a function the user defined has its real oid (the one pg_proc shows); built-in functions and operators have no catalog rows here, so the name is kept as written under a stable oid
            if (kind == "regproc" || kind == "regprocedure") userFunction(kind, text)?.let { return it }
            val shown = text.removePrefix("pg_catalog.").removePrefix("public.")
            PgReg(16384L + (shown.hashCode().toLong() and 0xFFFFF), shown)
        }
    }

    internal fun regName(kind: String, oid: Long): String? = when (kind) {
        "regtype" -> PgTypes.byOid(oid.toInt())?.let { TypeSupport.display(it) } ?: userTypeNamed(oid) ?: RegistryTypes.typeName(PostgresVersion.default.major, oid).takeIf { it != oid.toString() } ?: catalogTypeName(oid)
        "regnamespace" -> db.schemaNames().firstOrNull { Catalogs.namespaceOid(it) == oid }
        "regrole" -> if (oid == 10L) userName else if (oid == 6171L) "pg_database_owner" else db.roleNameOf(oid)
        "regcollation" -> Collations.nameOf(oid)?.let { Library.quoteIdent(it) }
        "regdictionary" -> Dictionaries.nameOf(oid)?.let { Library.quoteIdent(it) }
        "regproc", "regprocedure" -> db.allFunctions().firstOrNull { db.oidOf(it) == oid }?.let { f ->
            val name = Library.quoteIdent(f.name).let { n -> if (f.schema in relationPath()) n else Library.quoteIdent(f.schema) + "." + n }
            if (kind == "regprocedure") name + "(" + f.inputParams.joinToString(",") { TypeSupport.display(it.type) } + ")" else name }
        else -> null
    }

    /** The name of a type an extension added (`ghstore`, `tablefunc_crosstab_2`), from `pg_type`; arrays print as their element type with `[]`. */
    private fun catalogTypeName(oid: Long): String? {
        if (db.extensionBases.isEmpty()) return null
        val types = catalogMaps("pg_type")
        val row = types.firstOrNull { it["oid"] == oid } ?: return null
        fun qualified(r: Map<String, Any?>) = (db.schemaNames().firstOrNull { Catalogs.namespaceOid(it) == r["typnamespace"] } ?: "pg_catalog").let { sc -> if (sc in relationPath() || sc == "pg_catalog") r["typname"] as String else "$sc." + r["typname"] }
        val elem = row["typelem"] as? Long ?: 0L
        return if ((row["typname"] as String).startsWith("_") && elem != 0L) (regName("regtype", elem) ?: return null) + "[]" else qualified(row)
    }

    /** The name of the enum, domain, composite or range type with this oid, as `regtype` prints it. */
    private fun userTypeNamed(oid: Long): String? {
        fun q(schema: String, n: String) = if (schema in relationPath()) n else "$schema.$n"
        db.allComposites().firstOrNull { db.oidOf(it) == oid }?.let { return q(it.schema, it.typeName!!) }
        db.allComposites().firstOrNull { db.oidOf(Pair(it, "array")) == oid }?.let { return q(it.schema, it.typeName!!) + "[]" }
        db.allCustomRanges().firstOrNull { it.oid.toLong() == oid }?.let { return q(it.schema, it.name) }
        db.allCustomRanges().firstOrNull { it.multirange.oid.toLong() == oid }?.let { return q(it.schema, it.multirange.name) }
        db.allCustomRanges().firstOrNull { it.multirange.arrayOid.toLong() == oid }?.let { return q(it.schema, it.multirange.name) + "[]" }
        db.allCustomRanges().firstOrNull { it.arrayOid.toLong() == oid }?.let { return q(it.schema, it.name) + "[]" }
        db.allDomains().firstOrNull { db.oidOf(Pair(it, "array")) == oid }?.let { return q(it.schema, it.name) + "[]" }
        db.allEnums().firstOrNull { it.arrayOid.toLong() == oid }?.let { return q(it.schema, it.name) + "[]" }
        db.allEnums().firstOrNull { it.oid.toLong() == oid }?.let { return q(it.schema, TypeSupport.display(it)) }
        db.allDomains().firstOrNull { it.domainOid.toLong() == oid }?.let { return q(it.schema, TypeSupport.display(it)) }
        return null
    }

    /**
     * A stack or heap overflow is an [Error], which no `catch (e: Exception)` of the server sees: it used to end the connection's thread and with it the client's
     * connection. PostgreSQL turns both into errors of the statement (54001 stack depth limit exceeded, 53200 out of memory) and the session goes on; so does Lethe.
     */
    private fun crashSafe(e: Throwable): Throwable = when (e) {
        is StackOverflowError -> PgException("54001", "stack depth limit exceeded").also { it.hint = "Increase the configuration parameter \"max_stack_depth\" (currently ${settings["max_stack_depth"] ?: "2MB"}), after ensuring the platform's stack depth limit is adequate." }
        is OutOfMemoryError -> PgException("53200", "out of memory").also { it.detail = "Failed on a request that did not fit in the memory of this JVM." }
        else -> e
    }

    /** The relation with this oid and the partitioned tables above it, nearest first (nothing for a relation that is no partition). */
    internal fun partitionAncestors(oid: Long?): List<Long> {
        if (oid == null) return emptyList()
        var t = db.allTables().firstOrNull { db.oidOf(it) == oid }?.takeIf { it.partitionParent != null } ?: return emptyList()
        val out = arrayListOf(oid)
        while (true) { val p = t.partitionParent ?: break; out += db.oidOf(p); t = p }
        return out
    }

    /** Reads values the client sent (a bind parameter written as text) with this session's name lookups at hand: `'app.double'::regproc` needs the catalog. */
    fun <T> reading(body: () -> T): T {
        enter()
        return body()
    }

    private fun <T> guarded(body: () -> T): T {
        RegClass.resolver.set { n -> relationOid(n) }
        RegObjects.resolver.set { kind, text -> regObject(kind, text) }
        RegObjects.namer.set { kind, oid -> regName(kind, oid) }
        if (explicit && failed) throw PgException(SqlState.IN_FAILED_SQL_TRANSACTION, "current transaction is aborted, commands ignored until end of transaction block")
        val auto = !explicit
        if (auto) { xid = mgr.begin(); family.clear(); family += xid; txStart = engine.nowMicros(); xactStartMicros = txStart }
        val r = try { body() } catch (e: Throwable) {
            // convert first: a stack overflow is reported as an error of the statement, and the rollback below may itself run out of stack at this depth, in which
            // case the outer levels (shallower) finish the job when they see the converted error
            val converted = crashSafe(e)
            try { if (auto) finish(false) else abortCurrentLevel() } catch (again: StackOverflowError) { if (converted !is PgException) throw again }
            throw converted
        }
        if (auto) finish(true)          // a deferred check that fails here rolls the statement back and raises its error
        return r
    }

    /** Settings changed with SET LOCAL, to be put back when the transaction ends. */
    private val localSaved = LinkedHashMap<String, String?>()
    private val localNames = HashSet<String>()
    private fun saveLocal(name: String) { if (name !in localSaved) localSaved[name] = settings[name]; localNames += name }
    /** A plain SET takes over from an earlier SET LOCAL of the same name: its value survives the transaction. */
    private fun sessionSet(name: String) { localSaved.remove(name); localNames.remove(name) }
    /** Puts every setting back as it is now if the transaction (or savepoint level) is rolled back. */
    private fun rememberSettings() { val saved = LinkedHashMap(settings); val savedTz = tz; undo += { settings.clear(); settings.putAll(saved); tz = savedTz } }

    /**
     * An error inside a transaction block aborts the current (sub-)transaction at once, as Postgres does: its writes become invisible and anyone waiting
     * on it is released, without waiting for the client's ROLLBACK. The block stays in the failed state until ROLLBACK or ROLLBACK TO SAVEPOINT.
     */
    private fun abortCurrentLevel() {
        failed = true
        mgr.abort(xid); db.advisory.wakeAll()
        if (savepoints.isEmpty()) db.ssi.end(pid)          // a failed top-level transaction gives up its predicate locks and dependencies at once, which also lets a waiting DEFERRABLE transaction go on
        val floor = savepoints.lastOrNull()?.undoIndex ?: 0
        while (undo.size > floor) undo.removeAt(undo.size - 1).invoke()
    }

    private fun finish(commit0: Boolean) {
        var commit = commit0
        var deferredFailure: PgException? = null
        if (commit && deferredChecks.isNotEmpty()) try { runDeferred(null) } catch (e: PgException) { commit = false; deferredFailure = e }          // a failing deferred check turns the commit into a rollback
        if (commit && tempSchema != null) try { runOnCommit() } catch (e: PgException) { commit = false; deferredFailure = e }
        val sx = if (commit) db.ssi.current(pid) else null
        if (sx != null) try { db.ssi.preCommit(sx) } catch (e: PgException) { commit = false; deferredFailure = e }          // a serializable transaction that closes a dangerous cycle cannot commit
        deferredChecks.clear(); deferAll = null; deferNames.clear()
        cursors.transactionEnded()
        finishNow(commit)
        if (deferredFailure != null) throw deferredFailure
    }

    private fun finishNow(commit: Boolean) {
        // SET LOCAL values end with the transaction (a rollback restores everything through the undo log below)
        if (commit) for (n in localNames) { val v = localSaved[n]; if (n == "timezone") setTimeZone(v ?: "UTC") else if (v == null) { if (n.contains('.')) settings[n] = "" else settings.remove(n) } else settings[n] = v }
        localSaved.clear(); localNames.clear()
        if (commit) mgr.commitAll(family) else { mgr.abortAll(family); undo.asReversed().forEach { it() } }
        db.advisory.transactionEnded(family.toList()); db.tableLocks.transactionEnded(family.toList())
        db.ssi.current(pid)?.let { x -> if (commit) db.ssi.committed(x) else db.ssi.end(pid) }
        // a transaction that ended well sends what it queued; listen changes become visible to senders now (after an abort the undo log already restored the set)
        val sent = if (commit) pendingNotify.toList() else emptyList()
        pendingNotify.clear()
        if (listenDirty) { db.notifier.register(this, listening.toSet()); listenDirty = false }
        if (sent.isNotEmpty()) db.notifier.publish(pid, sent)
        undo.clear(); family.clear(); savepoints.clear(); xid = 0; loDescriptors.clear(); loLastSaved = null
        txIsolation = null; txReadOnly = false; txDeferrable = false; ssiSafe = false; rrBase = null; snapshotTaken = false; txPin = 0
        if (db.vacuumDue()) db.vacuum()
    }

    internal val inTransactionBlock: Boolean get() = explicit && (!implicit || implicitBlock)

    // ---- deferred constraint checks ------------------------------------------------------------------------------------------------------
    /** A foreign-key or uniqueness check postponed to the end of the transaction (or to SET CONSTRAINTS ... IMMEDIATE); [constraint] names the constraint it belongs to. */
    internal class DeferredCheck(val constraint: String, val run: () -> Unit)
    private val deferredChecks = ArrayList<DeferredCheck>()
    private var deferAll: Boolean? = null
    private val deferNames = HashMap<String, Boolean>()

    /** Is a check of constraint [name] postponed right now? Only a deferrable constraint can be; SET CONSTRAINTS overrides its declared mode for the rest of the transaction. */
    internal fun isDeferred(name: String, deferrable: Boolean, initially: Boolean): Boolean {
        if (!deferrable) return false
        deferNames[name]?.let { return it }
        deferAll?.let { return it }
        return initially
    }

    internal fun queueDeferred(c: DeferredCheck) { deferredChecks += c; undo += { deferredChecks.remove(c) } }

    private fun runDeferred(only: Set<String>?) {
        val due = deferredChecks.filter { only == null || it.constraint in only }
        deferredChecks.removeAll(due.toSet())
        for (c in due) c.run()
    }

    private fun setConstraints(st: S.SetConstraints): Result {
        if (!explicit) { return Result.Command("SET CONSTRAINTS") }          // outside a transaction block it has no effect (Postgres warns)
        val given = st.names
        if (given == null) { deferAll = st.deferred; deferNames.clear(); if (!st.deferred) runDeferred(null) }
        else {
            val names = given.map { it.name }
            for (n in names) {
                val fk = db.allTables().flatMap { it.foreignKeys }.firstOrNull { it.name == n }
                val uc = db.allTables().flatMap { it.constraints }.firstOrNull { it.name == n && !it.isIndex }
                val ct = db.allTables().flatMap { it.triggers }.firstOrNull { it.constraint && it.name == n }
                if (fk == null && uc == null && ct == null) throw PgException(SqlState.UNDEFINED_OBJECT, "constraint \"$n\" does not exist")
                if (!(fk?.deferrable ?: uc?.deferrable ?: ct!!.deferrable)) throw PgException(if (fk == null && uc == null) "42809" else "55000", "constraint \"$n\" is not deferrable")
            }
            for (n in names) deferNames[n] = st.deferred
            if (!st.deferred) runDeferred(names.toSet())
        }
        return Result.Command("SET CONSTRAINTS")
    }

    // ---- isolation level and read-only mode ----------------------------------------------------------------------------------------------
    private var txIsolation: String? = null
    /** `BEGIN ISOLATION LEVEL SERIALIZABLE READ ONLY DEFERRABLE`: the first snapshot waits until it is known to be safe. */
    private var txDeferrable = false
    /** Set while the first snapshot of a deferrable transaction waits (`wait_event` SafeSnapshot). */
    @Volatile internal var safeSnapshotWait = false
    /** True once a deferrable transaction got a safe snapshot: it is not tracked for serialization failures. */
    internal var ssiSafe = false
    private var txReadOnly = false
    private var rrBase: Snapshot? = null
    private var snapshotTaken = false
    /** True when statements run at REPEATABLE READ: a write that meets a version committed after the snapshot fails with 40001 instead of following it. */
    internal val repeatableRead: Boolean get() = (if (explicit) txIsolation else settings["default_transaction_isolation"]) in setOf("repeatable read", "serializable")
    internal val serializable: Boolean get() = (if (explicit) txIsolation else settings["default_transaction_isolation"]) == "serializable"
    private fun readOnlyNow() = if (explicit) txReadOnly else settings["default_transaction_read_only"] == "on"
    internal fun checkWritable(what: String) { if (readOnlyNow()) throw PgException("25006", "cannot execute $what in a read-only transaction") }

    /** Writing to a temporary table is allowed in a read-only transaction (and nothing else is): [target] names the table or view being written. */
    internal fun checkWritableTo(what: String, target: QName?) {
        if (!readOnlyNow()) return
        val temp = target?.let { n -> try { val sch = schemaOf(n); isTempSchema(sch) && (db.table(sch, n.name) != null || db.view(sch, n.name) != null) } catch (e: PgException) { false } } ?: false
        if (!temp) checkWritable(what)
    }

    /** A data-modifying WITH query counts as a write of its target, reported under the statement's own command (SELECT). */
    private fun checkModifyingCtes(st: S.Select) {
        if (!readOnlyNow()) return
        for (c in st.with) when (val m = c.modifying) { is S.Insert -> checkWritableTo("SELECT", m.table); is S.Update -> checkWritableTo("SELECT", m.table.name); is S.Delete -> checkWritableTo("SELECT", m.table.name); else -> {} }
    }

    /** Canonical level text; SERIALIZABLE is not built yet and fails loudly rather than behaving differently in silence. */
    private fun isolationLevel(text: String): String = when (val l = text.lowercase().trim().replace(Regex("\\s+"), " ")) {
        "read uncommitted", "read committed", "repeatable read" -> l
        "serializable" -> "serializable"
        else -> throw PgException("22023", "invalid value for parameter \"default_transaction_isolation\": \"$text\"")
    }

    private fun comment(st: S.Comment): Result {
        when (st.objectType) {
            "OBJECT_FDW", "OBJECT_FOREIGN_SERVER" -> foreignData.requireForComment(st.objectType, st.names.last())
            "OBJECT_PUBLICATION" -> publications.requireForComment(st.names.last())
            "OBJECT_POLICY" -> {
                val t = tableOf(QName(if (st.names.size == 3) st.names[0] else null, st.names[st.names.size - 2]))
                if (t.policies.none { it.name == st.names.last() }) throw PgException(SqlState.UNDEFINED_OBJECT, "policy \"${st.names.last()}\" for table \"${t.name}\" does not exist")
            }
            "OBJECT_DOMCONSTRAINT" -> {
                val domainName = st.names.dropLast(1).joinToString(".")
                val d = db.domainType(domainName) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${st.names.dropLast(1).last()}\" does not exist")
                if (d.checks.none { it.name == st.names.last() }) throw PgException(SqlState.UNDEFINED_OBJECT, "constraint \"${st.names.last()}\" for domain ${d.name} does not exist")
            }
            "OBJECT_TSCONFIGURATION" -> {
                val c = userTsConfig(st.names.joinToString(".")) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "text search configuration \"${st.names.last()}\" does not exist")
                val key = "OBJECT_TSCONFIGURATION:" + db.oidOf(c)
                if (st.text == null) db.comments.remove(key) else db.comments[key] = st.text!!
                return Result.Command("COMMENT")
            }
            "OBJECT_CAST" -> {
                val c = st.args?.let { a -> casts.find(TypeSupport.unwrap(TypeSupport.resolve(a[0])), TypeSupport.unwrap(TypeSupport.resolve(a[1]))) }
                    ?: throw PgException(SqlState.UNDEFINED_OBJECT, "cast from type ${st.names.firstOrNull()} to type ${st.names.lastOrNull()} does not exist")
                val key = "OBJECT_CAST:" + db.oidOf(c)
                if (st.text == null) db.comments.remove(key) else db.comments[key] = st.text!!
                return Result.Command("COMMENT")
            }
            "OBJECT_OPERATOR" -> {
                val args = st.args ?: emptyList()
                val ref = S.OperatorRef(QName(if (st.names.size == 2) st.names[0] else null, st.names.last()), args.getOrNull(0), args.getOrNull(1))
                val u = operators.find(ref) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${st.names.last()}")
                val key = "OBJECT_OPERATOR:" + db.oidOf(u)
                if (st.text == null) db.comments.remove(key) else db.comments[key] = st.text!!
                return Result.Command("COMMENT")
            }
            "OBJECT_COLLATION" -> {
                val written = st.names.joinToString(".")
                val c = userCollation(written) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "collation \"${st.names.last()}\" for encoding \"UTF8\" does not exist")
                val key = "OBJECT_COLLATION:" + db.oidOf(c)
                if (st.text == null) db.comments.remove(key) else db.comments[key] = st.text!!
                return Result.Command("COMMENT")
            }
            "OBJECT_STATISTIC_EXT" -> {
                val o = statistics.lookup(QName(if (st.names.size == 2) st.names[0] else null, st.names.last())) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "statistics object \"${st.names.last()}\" does not exist")
                val key = "OBJECT_STATISTIC_EXT:" + db.oidOf(o)
                if (st.text == null) db.comments.remove(key) else db.comments[key] = st.text!!
                return Result.Command("COMMENT")
            }
            "OBJECT_FOREIGN_TABLE" -> {
                val t = tableOf(QName(if (st.names.size == 2) st.names[0] else null, st.names.last()))
                if (t.foreignServer == null) throw PgException("42809", "\"${t.name}\" is not a foreign table")
            }
            "OBJECT_TABLE", "OBJECT_COLUMN" -> {
                val tn = if (st.objectType == "OBJECT_TABLE") st.names else st.names.dropLast(1)
                val t = tableOf(QName(if (tn.size == 2) tn[0] else null, tn.last()))
                if (st.objectType == "OBJECT_TABLE" && t.foreignServer != null) throw PgException("42809", "\"${t.name}\" is not a table")
                if (st.objectType == "OBJECT_COLUMN" && t.columnIndex(st.names.last()) < 0) throw PgException(SqlState.UNDEFINED_COLUMN, "column \"${st.names.last()}\" of relation \"${t.name}\" does not exist")
            }
        }
        val key = (if (st.objectType == "OBJECT_FOREIGN_TABLE") "OBJECT_TABLE" else st.objectType) + ":" + st.names.joinToString(".")
        if (st.text == null) db.comments.remove(key) else db.comments[key] = st.text!!
        return Result.Command("COMMENT")
    }

    /** `DISCARD`: puts the session back to its just-connected state (what pools send when they hand a connection on). */
    private fun discard(what: String): Result {
        if (what == "ALL") {
            if (explicit && !implicit) throw PgException("25001", "DISCARD ALL cannot run inside a transaction block")
            resetVariable(S.ResetVariable(null))
            unlisten(null)
            db.advisory.releaseAllSessionLevel(pid)
            lastSeq.clear(); lastNextval = null
            cursors.open.clear()
            statementDeallocator?.invoke(null)
            sqlPrepared.clear()
        } else if (what == "SEQUENCES") { lastSeq.clear(); lastNextval = null }
        if (what == "ALL" || what == "TEMP") dropTempObjects()
        return Result.Command("DISCARD $what")
    }

    private fun setTransaction(st: S.SetTransaction): Result {
        if (st.session) {
            rememberSettings()
            st.isolation?.let { settings["default_transaction_isolation"] = isolationLevel(it) }
            st.readOnly?.let { settings["default_transaction_read_only"] = if (it) "on" else "off" }
            return Result.Command("SET")
        }
        if (!explicit) return Result.Command("SET")                  // Postgres only warns that no transaction is in progress
        if (failed) throw PgException(SqlState.IN_FAILED_SQL_TRANSACTION, "current transaction is aborted, commands ignored until end of transaction block")
        st.isolation?.let {
            val level = isolationLevel(it)
            if (snapshotTaken || savepoints.isNotEmpty()) throw PgException("25001", "SET TRANSACTION ISOLATION LEVEL must be called before any query")
            txIsolation = level
        }
        st.readOnly?.let { ro ->
            if (!ro && txReadOnly && snapshotTaken) throw PgException("25001", "transaction read-write mode must be set before any query")
            txReadOnly = ro
        }
        return Result.Command("SET")
    }

    internal fun snapshot(): Snapshot {
        if (System.getProperty("lethe.ssi.debug") != null) System.err.println("SNAP pid=$pid explicit=$explicit def=$txDeferrable ro=$txReadOnly iso=$txIsolation taken=$snapshotTaken")
        if (explicit && txDeferrable && txReadOnly && txIsolation == "serializable" && !snapshotTaken) waitForSafeSnapshot()
        snapshotTaken = true
        if (explicit && (txIsolation == "repeatable read" || txIsolation == "serializable")) { val base = rrBase ?: mgr.snapshot(family).also { rrBase = it; txPin = pinnedHorizon }; return base.withOwn(family) }
        return mgr.snapshot(family)
    }

    /** What a name stands for: "table" (also a materialized view), "view", "sequence", or null when nothing of that name is visible. */
    private fun relationKind(n: QName): String? {
        val sch = try { schemaOf(n) } catch (e: PgException) { return null }
        return when { db.table(sch, n.name) != null -> "table"; db.view(sch, n.name) != null -> "view"; db.sequence(sch, n.name) != null -> "sequence"; else -> null }
    }

    /** DDL that names a relation of the wrong kind (an index on a view, TRUNCATE of a sequence, ...) fails with 42809 like the server, before the statement looks further. */
    private fun ddlKindCheck(stmt: S) {
        fun notA(what: String, n: QName): Nothing = throw PgException("42809", "\"${n.name}\" is not a $what")
        if (readOnlyNow()) return          // a read-only transaction refuses first (25006)
        when (stmt) {
            is S.CreateIndex -> relationKind(stmt.table)?.takeIf { it != "table" }?.let { k -> throw PgException("42809", "cannot create index on relation \"${stmt.table.name}\"").withDetail("This operation is not supported for ${k}s.") }
            is S.Truncate -> stmt.tables.forEach { n -> if (relationKind(n).let { it == "view" || it == "sequence" }) notA("table", n) }
            is S.DropSequence -> stmt.names.forEach { n -> if (relationKind(n).let { it == "table" || it == "view" }) throw PgException("42809", "\"${n.name}\" is not a sequence") }
            is S.Comment -> if (stmt.objectType == "OBJECT_TABLE" && stmt.names.isNotEmpty() && relationKind(QName(stmt.names.dropLast(1).lastOrNull(), stmt.names.last())) == "sequence") notA("table", QName(null, stmt.names.last()))
            is S.AlterTable -> if (stmt.commands.firstOrNull() is S.AlterCommand.AddColumn || stmt.commands.firstOrNull() is S.AlterCommand.DropColumn) relationKind(stmt.table)?.takeIf { it == "view" || it == "sequence" }?.let { k ->
                throw PgException("42809", "ALTER action ${if (stmt.commands.first() is S.AlterCommand.AddColumn) "ADD COLUMN" else "DROP COLUMN"} cannot be performed on relation \"${stmt.table.name}\"").withDetail("This operation is not supported for ${k}s.") }
            else -> {}
        }
    }

    /** DDL on a name in a schema that does not exist says so (3F000), where reading or writing rows says the relation does not exist (42P01), as the server does. */
    private fun ddlSchemaCheck(stmt: S) {
        fun check(n: QName, ifExists: Boolean) {
            val written = n.schema ?: return
            if (ifExists) return
            val sch = schemaFor(written)
            if (sch != "pg_temp" && sch != "pg_catalog" && sch != "information_schema" && !db.hasSchema(sch)) throw PgException(SqlState.INVALID_SCHEMA_NAME, "schema \"$written\" does not exist")
        }
        when (stmt) {
            is S.DropTable -> stmt.names.forEach { check(it, stmt.ifExists) }
            is S.DropView -> stmt.names.forEach { check(it, stmt.ifExists) }
            is S.DropSequence -> stmt.names.forEach { check(it, stmt.ifExists) }
            is S.DropIndex -> stmt.names.forEach { check(it, stmt.ifExists) }
            is S.Truncate -> stmt.tables.forEach { check(it, false) }
            is S.AlterTable -> check(stmt.table, stmt.ifExists)
            is S.CreateIndex -> check(stmt.table, false)
            is S.Grant -> if (!stmt.allInSchema && stmt.kind in setOf("TABLE", "OBJECT_TABLE", "SEQUENCE", "OBJECT_SEQUENCE")) stmt.objects.forEach { check(it.name, false) }
            is S.Comment -> if (stmt.objectType in setOf("OBJECT_TABLE", "OBJECT_VIEW", "OBJECT_INDEX", "OBJECT_SEQUENCE", "OBJECT_MATVIEW") && stmt.names.size >= 2) check(QName(stmt.names.dropLast(1).last(), stmt.names.last()), false)
                else if (stmt.objectType == "OBJECT_COLUMN" && stmt.names.size >= 3) check(QName(stmt.names[stmt.names.size - 3], stmt.names[stmt.names.size - 2]), false)
            else -> {}
        }
    }

    private fun bindStatement(stmt: S, a: Analyzer, sql: String): Prepared {
        usesSystemColumns = SYSTEM_COLUMN_WORDS.containsMatchIn(sql)          // plans carry ctid, xmin and the rest only when the text mentions them
        lockDdlTables(stmt)
        val lockPlan = lockPlanOf(stmt)
        applyLockPlan(lockPlan)                // PostgreSQL locks while analysing, so a statement waits for a table another session is changing before it fails to find (or finds) it
        enforce.before(stmt)
        val gen = db.schemaGeneration.get()
        fun prepared(cols: List<ColumnInfo>?, control: Boolean = false, run: (List<Any?>) -> Result) =
            Prepared(sql, (1..(a.paramTypes.keys.maxOrNull() ?: 0)).map { a.paramTypes[it]?.takeIf { t -> t !== UnknownType } ?: Text }, cols, control, run).also { it.generation = gen }
        ddlSchemaCheck(stmt)
        ddlKindCheck(stmt)
        return when (stmt) {
            is S.Select -> { val p = queries.planSelect(stmt, a); prepared(p.columns) { params -> applyLockPlan(lockPlan); ssiRead(stmt, params); if (stmt.locking.isNotEmpty()) checkWritable("SELECT FOR UPDATE/SHARE"); checkModifyingCtes(stmt); exec(params) { ctx -> Result.Rows(p.columns, p.run(ctx, snapshot())) } } }
            is S.Insert -> { val p = dml.planInsert(stmt, a); prepared(p.columns) { params -> checkWritableTo("INSERT", stmt.table); applyLockPlan(lockPlan); exec(params) { ctx -> p.run(ctx) } } }
            is S.Update -> { val p = dml.planUpdate(stmt, a); prepared(p.columns) { params -> checkWritableTo("UPDATE", stmt.table.name); applyLockPlan(lockPlan); ssiRead(stmt, params); exec(params) { ctx -> p.run(ctx) } } }
            is S.Delete -> { val p = dml.planDelete(stmt, a); prepared(p.columns) { params -> checkWritableTo("DELETE", stmt.table.name); applyLockPlan(lockPlan); ssiRead(stmt, params); exec(params) { ctx -> p.run(ctx) } } }
            is S.Merge -> { val p = dml.planMerge(stmt, a); prepared(p.columns) { params -> checkWritableTo("MERGE", stmt.table.name); applyLockPlan(lockPlan); exec(params) { ctx -> p.run(ctx) } } }
            is S.Explain -> prepared(listOf(ColumnInfo("QUERY PLAN", Text))) { params ->
                val analyze = stmt.options["analyze"] in setOf("true", "on")
                var actual: Pair<Long, Double>? = null
                val inner = bindStatement(stmt.query, a, sql)          // the statement is analysed first: its errors (unknown column, GROUP BY rules, privileges) are the server's
                if (analyze) {
                    // the statement really runs (an UPDATE or DELETE takes effect in the current transaction), as on the server
                    val t0 = System.nanoTime()
                    val r = inner.run(params)
                    val n = when (r) { is Result.Rows -> r.rows.size.toLong(); is Result.Command -> r.count; else -> 0L }
                    actual = n to (System.nanoTime() - t0) / 1.0e6
                }
                Result.Rows(listOf(ColumnInfo("QUERY PLAN", Text)), Planner(this).explain(stmt, a, actual).map { arrayOf<Any?>(it) }, "EXPLAIN")
            }
            is S.CreateTable -> prepared(null) { checkWritable("CREATE TABLE"); schemaChanged { ddl.createTable(stmt) } }
            is S.DropTable -> prepared(null) { checkWritable("DROP TABLE"); lockDdlTables(stmt); schemaChanged { ddl.dropTable(stmt) } }
            is S.AlterTable -> prepared(null) { checkWritable("ALTER TABLE"); lockDdlTables(stmt); schemaChanged { ddl.alterTable(stmt) } }
            is S.CreateTrigger -> prepared(null) { checkWritable("CREATE TRIGGER"); lockDdlTables(stmt); schemaChanged { ddl.createTrigger(stmt) } }
            is S.DropTrigger -> prepared(null) { checkWritable("DROP TRIGGER"); schemaChanged { ddl.dropTrigger(stmt) } }
            is S.CreatePolicy -> prepared(null) { checkWritable("CREATE POLICY"); schemaChanged { ddl.createPolicy(stmt) } }
            is S.AlterPolicy -> prepared(null) { checkWritable("ALTER POLICY"); schemaChanged { ddl.alterPolicy(stmt) } }
            is S.DropPolicy -> prepared(null) { checkWritable("DROP POLICY"); schemaChanged { ddl.dropPolicy(stmt) } }
            is S.RenamePolicy -> prepared(null) { checkWritable("ALTER POLICY"); schemaChanged { ddl.renamePolicy(stmt) } }
            is S.CreateFunction -> prepared(null) { checkWritable("CREATE FUNCTION"); schemaChanged { ddl.createFunction(stmt) } }
            is S.CreateTsConfig -> prepared(null) { checkWritable("CREATE TEXT SEARCH CONFIGURATION"); schemaChanged { tsConfigs.create(stmt) } }
            is S.AlterTsConfig -> prepared(null) { checkWritable("ALTER TEXT SEARCH CONFIGURATION"); schemaChanged { tsConfigs.alter(stmt) } }
            is S.DropTsConfig -> prepared(null) { checkWritable("DROP TEXT SEARCH CONFIGURATION"); schemaChanged { tsConfigs.drop(stmt) } }
            is S.CreateCast -> prepared(null) { checkWritable("CREATE CAST"); schemaChanged { casts.create(stmt) } }
            is S.DropCast -> prepared(null) { checkWritable("DROP CAST"); schemaChanged { casts.drop(stmt) } }
            is S.CreateOperator -> prepared(null) { checkWritable("CREATE OPERATOR"); schemaChanged { operators.create(stmt) } }
            is S.AlterOperator -> prepared(null) { checkWritable("ALTER OPERATOR"); schemaChanged { operators.alter(stmt) } }
            is S.DropOperator -> prepared(null) { checkWritable("DROP OPERATOR"); schemaChanged { operators.drop(stmt) } }
            is S.CreateForeignDataWrapper ->
                prepared(null) { checkWritable("CREATE FOREIGN DATA WRAPPER"); schemaChanged { foreignData.createWrapper(stmt) } }
            is S.AlterForeignDataWrapper ->
                prepared(null) { checkWritable("ALTER FOREIGN DATA WRAPPER"); schemaChanged { foreignData.alterWrapper(stmt) } }
            is S.CreateForeignServer -> prepared(null) { checkWritable("CREATE SERVER"); schemaChanged { foreignData.createServer(stmt) } }
            is S.AlterForeignServer -> prepared(null) { checkWritable("ALTER SERVER"); schemaChanged { foreignData.alterServer(stmt) } }
            is S.CreateUserMapping -> prepared(null) { checkWritable("CREATE USER MAPPING"); schemaChanged { foreignData.createMapping(stmt) } }
            is S.AlterUserMapping -> prepared(null) { checkWritable("ALTER USER MAPPING"); schemaChanged { foreignData.alterMapping(stmt) } }
            is S.DropUserMapping -> prepared(null) { checkWritable("DROP USER MAPPING"); schemaChanged { foreignData.dropMapping(stmt) } }
            is S.DropForeign -> prepared(null) {
                checkWritable("DROP ${if (stmt.kind == "WRAPPER") "FOREIGN DATA WRAPPER" else "SERVER"}")
                schemaChanged { foreignData.drop(stmt) }
            }
            is S.CreatePublication -> prepared(null) { checkWritable("CREATE PUBLICATION"); schemaChanged { publications.create(stmt) } }
            is S.AlterPublication -> prepared(null) { checkWritable("ALTER PUBLICATION"); schemaChanged { publications.alter(stmt) } }
            is S.DropPublication -> prepared(null) { checkWritable("DROP PUBLICATION"); schemaChanged { publications.drop(stmt) } }
            is S.CreateCollation -> prepared(null) { checkWritable("CREATE COLLATION"); schemaChanged { collations.create(stmt) } }
            is S.AlterCollation -> prepared(null) { checkWritable("ALTER COLLATION"); schemaChanged { collations.alter(stmt) } }
            is S.DropCollation -> prepared(null) { checkWritable("DROP COLLATION"); schemaChanged { collations.drop(stmt) } }
            is S.CreateStatistics -> prepared(null) { checkWritable("CREATE STATISTICS"); schemaChanged { statistics.create(stmt) } }
            is S.AlterStatistics -> prepared(null) { checkWritable("ALTER STATISTICS"); schemaChanged { statistics.alter(stmt) } }
            is S.DropStatistics -> prepared(null) { checkWritable("DROP STATISTICS"); schemaChanged { statistics.drop(stmt) } }
            is S.CreateAggregate -> prepared(null) { checkWritable("CREATE AGGREGATE"); schemaChanged { ddl.createAggregate(stmt) } }
            is S.DropAggregate -> prepared(null) { checkWritable("DROP AGGREGATE"); schemaChanged { ddl.dropAggregate(stmt) } }
            is S.DropFunction -> prepared(null) { checkWritable("DROP FUNCTION"); schemaChanged { ddl.dropFunction(stmt) } }
            is S.Do -> prepared(null) {
                if (stmt.language != "plpgsql") throw PgException(SqlState.UNDEFINED_OBJECT, "language \"${stmt.language}\" does not exist")
                val saved = txControlOk; txControlOk = if (plFrames.isEmpty()) outsideTransactionBlock() else saved
                try { pl.runDo(stmt.body) } finally { txControlOk = saved }
                Result.Command("DO")
            }
            is S.Call -> {
                val cands = db.functionsNamed(stmt.name.schema ?: "public", stmt.name.name).ifEmpty { throw PgException(SqlState.UNDEFINED_FUNCTION, "procedure ${stmt.name.name} does not exist") }
                val (fn, bound) = UserFunctions.resolve(a, cands, stmt.args.map { a.bind(it, Scope.EMPTY) }) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "procedure ${stmt.name.name} does not exist")
                val outParams = fn.params.withIndex().filter { it.value.mode == "OUT" || it.value.mode == "INOUT" }
                val outColumns = if (outParams.isEmpty()) null else outParams.map { (i, p) -> ColumnInfo(p.name ?: "column${i + 1}", p.type) }
                prepared(outColumns) { params -> val ctx = EvalContext(params.toTypedArray(), this); val callArgs = bound.map { it.eval(emptyArray(), ctx) }; val saved = txControlOk; txControlOk = if (plFrames.isEmpty()) outsideTransactionBlock() else saved
                    val result = try { enforce.invoke(fn) { pl.call(fn, callArgs) } } finally { txControlOk = saved }
                    if (outColumns != null && result is ProcedureOut) Result.Rows(outColumns, listOf(result.values.toTypedArray()), "CALL") else Result.Command("CALL") }
            }
            is S.CreateRange -> prepared(null) { checkWritable("CREATE TYPE"); schemaChanged { ddl.createRange(stmt) } }
            is S.CreateComposite -> prepared(null) { checkWritable("CREATE TYPE"); schemaChanged { ddl.createComposite(stmt) } }
            is S.CreateEnum -> prepared(null) { checkWritable("CREATE TYPE"); schemaChanged { ddl.createEnum(stmt) } }
            is S.AlterEnum -> prepared(null) { checkWritable("ALTER TYPE"); schemaChanged { ddl.alterEnum(stmt) } }
            is S.DropType -> prepared(null) { checkWritable(if (stmt.domain) "DROP DOMAIN" else "DROP TYPE"); schemaChanged { if (stmt.domain) domains.drop(stmt) else ddl.dropType(stmt) } }
            is S.CreateView -> prepared(null) { checkWritable("CREATE VIEW"); schemaChanged { ddl.createView(stmt) } }
            is S.DropView -> prepared(null) { checkWritable("DROP VIEW"); schemaChanged { if (stmt.materialized) extras.dropMatView(stmt) else ddl.dropView(stmt) } }
            is S.SetConstraints -> prepared(null) { setConstraints(stmt) }
            is S.Copy -> prepared(null) { if (stmt.from) checkWritableTo("COPY FROM", stmt.table); copy.run(stmt) }
            is S.DeclareCursor -> prepared(null) { cursors.declare(stmt, sql) }
            is S.Fetch -> prepared(cursors.open[stmt.name]?.takeIf { !stmt.move }?.columns) { cursors.fetch(stmt) }
            is S.ClosePortal -> prepared(null) { cursors.close(stmt.name) }
            is S.CreateDomain -> prepared(null) { checkWritable("CREATE DOMAIN"); schemaChanged { domains.create(stmt) } }
            is S.AlterDomain -> prepared(null) { checkWritable("ALTER DOMAIN"); schemaChanged { domains.alter(stmt) } }
            is S.CreateSchema -> prepared(null) { checkWritable("CREATE SCHEMA"); schemaChanged { extras.createSchema(stmt) } }
            is S.DropSchema -> prepared(null) { checkWritable("DROP SCHEMA"); schemaChanged { extras.dropSchema(stmt) } }
            is S.SetSchema -> prepared(null) { checkWritable("ALTER ${stmt.kind}"); schemaChanged { extras.setSchema(stmt) } }
            is S.CreateExtension -> prepared(null) { checkWritable("CREATE EXTENSION"); schemaChanged { extras.createExtension(stmt) } }
            is S.DropExtension -> prepared(null) { checkWritable("DROP EXTENSION"); schemaChanged { extras.dropExtension(stmt) } }
            is S.CreateTableAs -> prepared(null) { checkWritable(if (stmt.materialized) "CREATE MATERIALIZED VIEW" else if (stmt.selectInto) "SELECT INTO" else "CREATE TABLE AS"); schemaChanged { extras.createTableAs(stmt) } }
            is S.RefreshMatView -> prepared(null) { checkWritable("REFRESH MATERIALIZED VIEW"); schemaChanged { extras.refreshMatView(stmt) } }
            is S.CreateRole -> prepared(null) { checkWritable("CREATE ROLE"); extras.createRole(stmt) }
            is S.RenameRole -> prepared(null) { checkWritable("ALTER ROLE"); schemaChanged { extras.renameRole(stmt) } }
            is S.AlterRole -> prepared(null) { checkWritable("ALTER ROLE"); extras.alterRole(stmt) }
            is S.Grant -> prepared(null) { checkWritable(if (stmt.isGrant) "GRANT" else "REVOKE"); schemaChanged { grants.grant(stmt) } }
            is S.GrantRole -> prepared(null) { checkWritable(if (stmt.isGrant) "GRANT" else "REVOKE"); schemaChanged { grants.grantRole(stmt) } }
            is S.AlterDefaultPrivileges -> prepared(null) { checkWritable("ALTER DEFAULT PRIVILEGES"); schemaChanged { grants.alterDefaultPrivileges(stmt) } }
            is S.RenameSchema -> prepared(null) { checkWritable("ALTER SCHEMA"); schemaChanged { extras.renameSchema(stmt) } }
            is S.AlterFunction -> prepared(null) { checkWritable("ALTER FUNCTION"); schemaChanged { extras.alterFunction(stmt) } }
            is S.RenameFunction -> prepared(null) { checkWritable("ALTER FUNCTION"); schemaChanged { extras.renameFunction(stmt) } }
            is S.Utility -> prepared(null) { extras.utility(stmt) }
            is S.AlterOwner -> prepared(null) {
                checkWritable("ALTER ${stmt.kind}")
                schemaChanged {
                    when (stmt.kind) {
                        "WRAPPER", "SERVER" -> foreignData.setOwner(stmt)
                        "PUBLICATION" -> publications.setOwner(stmt)
                        else -> extras.alterOwner(stmt)
                    }
                }
            }
            is S.OwnedBy -> prepared(null) { checkWritable(if (stmt.newOwner == null) "DROP OWNED" else "REASSIGN OWNED"); schemaChanged { extras.ownedBy(stmt) } }
            is S.DropRole -> prepared(null) { checkWritable("DROP ROLE"); extras.dropRole(stmt) }
            is S.Privileges -> prepared(null) { extras.privileges(stmt) }
            is S.CreateSequence -> prepared(null) { checkWritable("CREATE SEQUENCE"); schemaChanged { ddl.createSequence(stmt) } }
            is S.AlterSequence -> prepared(null) { checkWritable("ALTER SEQUENCE"); schemaChanged { ddl.alterSequence(stmt) } }
            is S.CreateDatabase -> prepared(null, control = true) { if (explicit && !implicit) throw PgException("25001", "CREATE DATABASE cannot run inside a transaction block"); (engine.host ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "CREATE DATABASE needs a server")).createDatabase(stmt.name, stmt.template); Result.Command("CREATE DATABASE") }
            is S.DropDatabase -> prepared(null, control = true) { if (explicit && !implicit) throw PgException("25001", "DROP DATABASE cannot run inside a transaction block"); (engine.host ?: throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "DROP DATABASE needs a server")).dropDatabase(stmt.name, stmt.ifExists, stmt.force); Result.Command("DROP DATABASE") }
            is S.RenameAny -> prepared(null) {
                checkWritable("ALTER ${stmt.kind}")
                val foreign = stmt.kind == "FOREIGN DATA WRAPPER" || stmt.kind == "SERVER"
                schemaChanged {
                    when {
                        stmt.kind == "PUBLICATION" -> publications.rename(stmt)
                        foreign -> foreignData.rename(stmt)
                        else -> ddl.renameAny(stmt)
                    }
                }
            }
            is S.RenameRelation -> prepared(null) { checkWritable("ALTER"); schemaChanged { ddl.renameRelation(stmt) } }
            is S.DropSequence -> prepared(null) { checkWritable("DROP SEQUENCE"); schemaChanged { ddl.dropSequence(stmt) } }
            is S.CreateIndex -> prepared(null) { checkWritable("CREATE INDEX"); lockDdlTables(stmt); schemaChanged { ddl.createIndex(stmt) } }
            is S.DropIndex -> prepared(null) { checkWritable("DROP INDEX"); schemaChanged { ddl.dropIndex(stmt) } }
            is S.Truncate -> prepared(null) { checkWritable("TRUNCATE"); lockDdlTables(stmt); schemaChanged { ddl.truncate(stmt) } }
            is S.Transaction -> prepared(null, control = true) { transaction(stmt) }
            is S.Maintenance -> prepared(null, control = true) {
                if (stmt.vacuum && explicit && !implicit) throw PgException("25001", "VACUUM cannot run inside a transaction block")
                val named = stmt.tables.map { tableOf(it) }
                for (table in named.filter { it.foreignServer != null }) {
                    if (!stmt.vacuum) foreignTables.noHandler(table)
                    notices += PgNotice("WARNING", "01000", "skipping \"${table.name}\" --- cannot vacuum non-tables or special system tables")
                }
                val targets = named.ifEmpty { db.allTables() }.filter { it.foreignServer == null }
                if (stmt.vacuum) { db.vacuum(); targets.forEach { it.data.layout.vacuum(); it.data.resetIndexEntries() } }          // dead tuples are given back (and their pages remembered) only by an explicit VACUUM
                val snap = snapshot()
                for (t in targets) {
                    val live = t.data.scan().filter { it.visibleTo(snap) }
                    t.relPages = t.data.layout.pageCount; t.relTuples = live.size.toFloat()
                    if (!stmt.vacuum) { val pl = Planner(this); for (n in t.indexNames()) t.indexRel[n] = pl.indexPages(t, n) to live.size.toFloat() }          // ANALYZE counts the indexes too
                    if (!stmt.vacuum) t.stats = Statistics.analyze(t, live.map { it.values })          // only ANALYZE computes column statistics
                }          // both leave the page and row counts in pg_class
                Result.Command(if (stmt.vacuum) "VACUUM" else "ANALYZE")
            }
            is S.Comment -> prepared(null) { comment(stmt) }
            is S.Discard -> prepared(null) { discard(stmt.what) }
            is S.Prepare -> prepared(null) {
                if (sqlPrepared.containsKey(stmt.name)) throw PgException("42P05", "prepared statement \"${stmt.name}\" already exists")
                if (stmt.query !is S.Select && stmt.query !is S.Insert && stmt.query !is S.Update && stmt.query !is S.Delete && stmt.query !is S.Merge)
                    throw PgException(SqlState.SYNTAX_ERROR, "syntax error at or near \"AS\"")
                val given = stmt.argTypes.map { TypeSupport.resolve(it) }
                val inner = Analyzer(session, HashMap<Int, PgType>().also { m -> given.forEachIndexed { i, t -> m[i + 1] = t } })
                val bound = bindStatement(stmt.query, inner, sql)          // analysed now, so a mistake is reported by PREPARE, as PostgreSQL does
                sqlPrepared[stmt.name] = SqlPrepared(stmt.query, bound.paramTypes, sql, engine.nowMicros(), bound.columns)
                Result.Command("PREPARE")
            }
            is S.ExecutePrepared -> {
                fun analyse(): Triple<SqlPrepared, Prepared, List<Bound>> {
                    val sp = sqlPrepared[stmt.name] ?: throw PgException("26000", "prepared statement \"${stmt.name}\" does not exist")
                    if (stmt.args.size != sp.types.size) throw PgException(SqlState.SYNTAX_ERROR, "wrong number of parameters for prepared statement \"${stmt.name}\"")
                        .also { it.detail = "Expected ${sp.types.size} parameters but got ${stmt.args.size}." }
                    val inner = bindStatement(sp.query, Analyzer(session, HashMap<Int, PgType>().also { m -> sp.types.forEachIndexed { i, t -> m[i + 1] = t } }), sp.text)
                    // the result a prepared statement returned when it was prepared is fixed: a schema change that alters it makes every later EXECUTE fail
                    val old = sp.columns; val now = inner.columns
                    if (old != null && (now == null || old.size != now.size || old.indices.any { old[it].name != now[it].name || old[it].type.oid != now[it].type.oid }))
                        throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cached plan must not change result type").also { it.routine = "RevalidateCachedQuery" }
                    val args = stmt.args.mapIndexed { i, e -> a.coerce(a.bind(e, Scope.EMPTY), sp.types[i], assignment = true, what = "parameter \$${i + 1}") }
                    return Triple(sp, inner, args)
                }
                val cols = if (sqlPrepared.containsKey(stmt.name)) analyse().second.columns else null
                prepared(cols) { params ->
                    val (_, inner, args) = analyse()
                    val ctx = EvalContext(params.toTypedArray(), this)
                    inner.run(args.map { it.eval(emptyArray(), ctx) })
                }
            }
            is S.Deallocate -> prepared(null) {
                if (stmt.name != null && sqlPrepared.remove(stmt.name) != null) return@prepared Result.Command("DEALLOCATE")
                if (stmt.name == null) sqlPrepared.clear()
                val ok = statementDeallocator?.invoke(stmt.name) ?: (stmt.name == null)
                if (!ok) throw PgException("26000", "prepared statement \"${stmt.name}\" does not exist")
                Result.Command("DEALLOCATE" + if (stmt.name == null) " ALL" else "")
            }
            is S.Listen -> prepared(null) { listen(stmt.channel); Result.Command("LISTEN") }
            is S.Unlisten -> prepared(null) { unlisten(stmt.channel); Result.Command("UNLISTEN") }
            is S.Notify -> prepared(null) { notify(stmt.channel, stmt.payload ?: ""); Result.Command("NOTIFY") }
            is S.SetTransaction -> prepared(null) { setTransaction(stmt) }
            is S.SetVariable -> prepared(null) { setVariable(stmt) }
            is S.ResetVariable -> prepared(null) { resetVariable(stmt) }
            is S.AlterSetting -> prepared(null) { alterSetting(stmt) }
            is S.ShowVariable -> { showValue(stmt.name); val cols = listOf(ColumnInfo(stmt.name, Text)); prepared(cols) { Result.Rows(cols, listOf(arrayOf<Any?>(showValue(stmt.name))), "SHOW") } }
        }
    }

    private fun <T> exec(params: List<Any?>, f: (EvalContext) -> T): T { if (explicit && repeatableRead) snapshot(); return f(EvalContext(params.toTypedArray(), this)) }          // a repeatable read or serializable transaction's snapshot is taken by its first query, whatever the query is

    // ---- transactions and settings ----------------------------------------------------------------------------------------------------

    private fun transaction(stmt: S.Transaction): Result {
        val kind = stmt.kind
        when (kind) {
            S.Transaction.Kind.BEGIN -> if (explicit) {
                // BEGIN inside the implicit block turns it into a real one, with the modes the statement names
                if (implicit) { implicit = false; stmt.isolation?.let { txIsolation = isolationLevel(it) }; stmt.readOnly?.let { txReadOnly = it }; txDeferrable = stmt.deferrable == true }
            } else {
                val level = stmt.isolation?.let { isolationLevel(it) } ?: settings["default_transaction_isolation"] ?: "read committed"
                txIsolation = level; txReadOnly = stmt.readOnly ?: (settings["default_transaction_read_only"] == "on"); txDeferrable = stmt.deferrable == true; rrBase = null; snapshotTaken = false
                explicit = true; failed = false; xid = mgr.begin(); family.clear(); family += xid; txStart = engine.nowMicros(); xactStartMicros = txStart }
            S.Transaction.Kind.COMMIT -> if (explicit) { val ok = !failed; implicit = false; explicit = false; failed = false; finish(ok); return Result.Command(if (ok) "COMMIT" else "ROLLBACK") }
            S.Transaction.Kind.ROLLBACK -> if (explicit) { implicit = false; explicit = false; failed = false; finish(false) }
            // max_prepared_transactions is 0, as in a server started with its defaults: nothing can be prepared, so there is nothing to commit or roll back
            S.Transaction.Kind.PREPARE -> {
                if (!explicit || implicit) return Result.Command("ROLLBACK")          // no transaction block: a warning, and the statement's own transaction ends
                if (failed) { implicit = false; explicit = false; failed = false; finish(false); return Result.Command("ROLLBACK") }
                implicit = false; explicit = false; failed = false; finish(false)          // the failed PREPARE ends the transaction block, it does not leave it aborted
                throw PgException("55000", "prepared transactions are disabled").also { it.hint = "Set \"max_prepared_transactions\" to a nonzero value." }
            }
            S.Transaction.Kind.COMMIT_PREPARED, S.Transaction.Kind.ROLLBACK_PREPARED -> {
                val what = if (kind == S.Transaction.Kind.COMMIT_PREPARED) "COMMIT PREPARED" else "ROLLBACK PREPARED"
                if (explicit && !implicit) throw PgException("25001", "$what cannot run inside a transaction block")
                throw PgException("42704", "prepared transaction with identifier \"${stmt.savepoint}\" does not exist")
            }
            S.Transaction.Kind.SAVEPOINT -> {
                if (!explicit || implicit) throw PgException("25P01", "SAVEPOINT can only be used in transaction blocks")
                if (failed) throw PgException(SqlState.IN_FAILED_SQL_TRANSACTION, "current transaction is aborted, commands ignored until end of transaction block")
                savepoints += Savepoint(stmt.savepoint!!, family.size, undo.size)
                xid = mgr.begin(family[0]); family += xid
            }
            S.Transaction.Kind.RELEASE -> {
                if (!explicit || implicit) throw PgException("25P01", "RELEASE SAVEPOINT can only be used in transaction blocks")
                val i = savepoints.indexOfLast { it.name == stmt.savepoint }.also { if (it < 0) throw PgException("3B001", "no such savepoint") }
                if (failed) throw PgException(SqlState.IN_FAILED_SQL_TRANSACTION, "current transaction is aborted, commands ignored until end of transaction block")
                while (savepoints.size > i) savepoints.removeAt(savepoints.size - 1)
            }
            S.Transaction.Kind.ROLLBACK_TO -> {
                if (!explicit || implicit) throw PgException("25P01", "ROLLBACK TO SAVEPOINT can only be used in transaction blocks")
                val i = savepoints.indexOfLast { it.name == stmt.savepoint }.also { if (it < 0) throw PgException("3B001", "no such savepoint") }
                val sp = savepoints[i]
                mgr.abortAll(family.subList(sp.familyIndex, family.size).toList()); db.advisory.wakeAll(); db.tableLocks.wakeAll()
                while (family.size > sp.familyIndex) family.removeAt(family.size - 1)
                while (undo.size > sp.undoIndex) undo.removeAt(undo.size - 1).invoke()
                while (savepoints.size > i + 1) savepoints.removeAt(savepoints.size - 1)      // the savepoint itself stays usable
                xid = mgr.begin(family[0]); family += xid
                failed = false
            }
        }
        return Result.Command(when (kind) { S.Transaction.Kind.SAVEPOINT -> "SAVEPOINT"; S.Transaction.Kind.RELEASE -> "RELEASE"; S.Transaction.Kind.ROLLBACK_TO -> "ROLLBACK"; S.Transaction.Kind.COMMIT_PREPARED -> "COMMIT PREPARED"; S.Transaction.Kind.ROLLBACK_PREPARED -> "ROLLBACK PREPARED"; else -> kind.name })
    }

    /** search_path is a list setting: Postgres re-prints it with `, ` between names and quotes the ones that need it (`"$user"`). */
    private fun canonicalList(raw: String): String {
        val parts = ArrayList<String>(); val cur = StringBuilder(); var quoted = false
        for (c in raw) { if (c == '"') { quoted = !quoted; cur.append(c) } else if (c == ',' && !quoted) { parts += cur.toString(); cur.clear() } else cur.append(c) }
        parts += cur.toString()
        return parts.map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }.joinToString(", ") { if (Regex("^[a-z_][a-z0-9_]*$").matches(it)) it else "\"" + it.replace("\"", "\"\"") + "\"" }
    }


    /** Roles of the SECURITY DEFINER functions being run (innermost last): current_user is the owner while one runs. */
    internal val definerRoles = ArrayList<String>()
    override fun currentUserName(): String = definerRoles.lastOrNull() ?: settings["role"]?.takeIf { !it.equals("none", true) && !it.equals("default", true) } ?: sessionUserName()
    override fun sessionUserName(): String = settings["session_authorization"]?.takeIf { !it.equals("none", true) && !it.equals("default", true) } ?: userName

    /** A connection whose startup user names an existing role without SUPERUSER is refused: it would get the privileges of a superuser here, silently. */
    /** A connection as an existing role needs that role to have LOGIN, as on the server; the role then gets exactly its own rights. Never refused with `lethe.privileges=off`. */
    internal fun startupRefusal(): PgException? {
        if (enforce.off || !db.roles.contains(userName)) return null          // a name that is no role is the bootstrap superuser
        val a = db.roleAttrs[userName] ?: RoleAttrs()
        if (!a.login) return PgException("28000", "role \"$userName\" is not permitted to log in")
        if (a.superuser) return null
        if (a.connectionLimit >= 0 && db.sessions.values.count { it !== this && it.userName == userName } >= a.connectionLimit) return PgException("53300", "too many connections for role \"$userName\"")
        if (!grants.holds(userName, 'd', "postgres", db.databaseAcls[databaseName], 'c')) return PgException("42501", "permission denied for database \"$databaseName\"")
        return null
    }

    /** With `-Dlethe.auth=password` a role that exists must send its password (the default is trust: any name connects, as with the embedded test servers of PostgreSQL). */
    internal fun passwordRequired(): Boolean = !enforce.off && System.getProperty("lethe.auth") == "password" && db.roles.contains(userName)

    /** The refusal for a wrong, missing or expired password (28P01), null when [password] is right. */
    internal fun passwordRefusal(password: String): PgException? {
        val a = db.roleAttrs[userName] ?: RoleAttrs()
        val stored = a.password
        val expired = (a.validUntil as? com.sunbeamforce.lethe.engine.types.PgTimestamp)?.let { it.micros < engine.nowMicros() } ?: false
        return if (stored == null || expired || !Passwords.matches(password, stored, userName)) PgException("28P01", "password authentication failed for user \"$userName\"") else null
    }


    private fun setVariable(s: S.SetVariable): Result {
        val name = s.name.lowercase()
        rememberSettings()
        if (s.local) saveLocal(name) else sessionSet(name)
        when {
            name == "timezone" -> setTimeZone(s.values.single())
            name == "role" || name == "session_authorization" -> {
                val r = s.values.singleOrNull() ?: ""
                val none = r.equals("none", true) || r.equals("default", true)
                if (!none && r != userName && !extras.isRole(r)) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "role \"$r\" does not exist")
                if (!none && !enforce.off) {          // who may switch: SET ROLE needs the SET option on the target through the session user; SET SESSION AUTHORIZATION needs a superuser login
                    if (name == "role") { val su = sessionUserName(); if (!db.isSuper(su) && r != su && r !in db.settableRoles(su)) throw PgException("42501", "permission denied to set role \"$r\"") }
                    else if (!db.isSuper(userName) && r != userName) throw PgException("42501", "permission denied to set session authorization \"$r\"")
                }
                run {
                    settings[name] = if (none) (if (name == "role") "none" else "default") else r
                    if (name == "session_authorization") settings["role"] = "none"          // a new session authorization starts without a role
                db.schemaGeneration.incrementAndGet()          // statements prepared under the old role are checked again
                }
            }
            name == "search_path" -> settings[name] = canonicalList(s.values.joinToString(","))
            name == "default_transaction_isolation" -> settings[name] = isolationLevel(s.values.single())
            name == "default_transaction_read_only" || name == "transaction_read_only" -> settings["default_transaction_read_only"] = when (s.values.single().lowercase()) { "on", "true", "yes", "1", "t", "y" -> "on"; "off", "false", "no", "0", "f", "n" -> "off"; else -> throw PgException("22023", "parameter \"default_transaction_read_only\" requires a Boolean value") }
            name == "default_text_search_config" -> { val v = s.values.singleOrNull() ?: ""; settings[name] = try { userTsConfig(v)?.let { it.schema + "." + it.name } ?: ("pg_catalog." + TextSearch.config(v)) } catch (e: PgException) { if (e.sqlState == SqlState.UNDEFINED_OBJECT) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid value for parameter \"default_text_search_config\": \"$v\"") else throw e } }
            name.contains('.') -> settings[name] = s.values.joinToString(", ")
            else -> settings[name] = checkedValue(name, s.values.joinToString(", ")) ?: if (name in defaults) s.values.joinToString(", ") else throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"${s.name}\"")
        }
        return Result.Command("SET")
    }

    private fun resetVariable(s: S.ResetVariable): Result {
        rememberSettings()
        if (s.name == null) localSaved.clear() else sessionSet(s.name!!.lowercase())
        if (s.name == null) { settings.clear(); settings.putAll(defaults); settings.putAll(resetValues); tz = resetValues["timezone"]?.let { parseZone(it) } ?: ZoneOffset.UTC } else {
            val n = s.name!!.lowercase()
            val def = Settings.find(n)
            if (n !in defaults && def == null && !n.contains('.')) throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"${s.name}\"")
            if (def != null) Settings.refusal(def)?.let { throw PgException("55P02", it) }
            if (n == "timezone") setTimeZone(resetValues[n] ?: "UTC") else settings[n] = resetValues[n] ?: defaults[n] ?: def?.let { Settings.bootValue(it) } ?: ""
        }
        return Result.Command("RESET")
    }

    private fun showValue(name: String): String {
        val n = name.lowercase()
        enforce.requireExamine(n)
        if (n == "transaction_isolation") return (if (explicit) txIsolation else settings["default_transaction_isolation"]) ?: "read committed"
        if (n == "transaction_read_only") return if (readOnlyNow()) "on" else "off"
        if (n == "session_authorization") return sessionUserName()
        val value = settings[n] ?: Settings.find(n)?.let { Settings.bootValue(it) } ?: throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"$name\"")
        return if (n == "log_min_messages" && engine.version.major >= 19) value.uppercase() else value          // SHOW prints 19's log_min_messages in capitals; current_setting() does not
    }

    // ---- name resolution shared by the statement kinds ---------------------------------------------------------------------------------

    /** The schemas unqualified names are looked up in, in order: the `search_path` setting without `$user` (there are no per-user schemas) and without schemas that do not exist. */
    internal fun searchPath(): List<String> {
        val raw = settings["search_path"] ?: "public"
        val c = pathCache
        val role = enforce.role()
        if (c != null && c.first === raw && c.third == db.schemaGeneration.get() && pathRole == role) return c.second
        pathRole = role
        val parsed = raw.split(',').map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() && it != "\$user" && db.hasSchema(it) && enforce.canUse(it) }
        pathCache = Triple(raw, parsed, db.schemaGeneration.get())
        return parsed
    }
    private var pathCache: Triple<String, List<String>, Long>? = null
    private var pathRole: String? = null

    /** The schema CREATE puts a new object in: the one named, or the first of the search path. */
    internal fun createSchemaOf(n: QName, persistence: Char = 'p'): String = createSchemaOf0(n, persistence).also { if (!isTempSchema(it)) enforce.requireSchema(it, 'C') else enforce.requireTemp(it) }
    private fun createSchemaOf0(n: QName, persistence: Char = 'p'): String {
        n.schema?.let {
            if (it == "pg_catalog" || it == "information_schema") throw PgException("42501", "permission denied to create \"$it.${n.name}\"")
            if (it == "pg_temp" || it == tempSchema) return ensureTempSchema()
            if (persistence == 't') throw PgException("42P16", "cannot create temporary relation in non-temporary schema")
            if (!db.hasSchema(it)) throw PgException(SqlState.INVALID_SCHEMA_NAME, "schema \"$it\" does not exist")
            if (isOtherTemp(it)) throw PgException("42P16", "cannot create relations in temporary schemas of other sessions")
            return it
        }
        if (persistence == 't') return ensureTempSchema()
        for (e in pathEntries()) { if (e == "pg_temp") return ensureTempSchema(); if (db.hasSchema(e) && !isOtherTemp(e)) return e }
        throw PgException("3F000", "no schema has been selected to create in")
    }

    // ---- temporary objects: they live in the schema pg_temp_<pid>, which exists from the first one until the session ends ----------------
    /** The schema holding this session's temporary objects, once it has created one. */
    @Volatile internal var tempSchema: String? = null
    /** The temporary tables with an ON COMMIT action, in creation order (entries for tables since dropped are skipped and pruned). */
    private val onCommitTables = ArrayList<Table>()

    internal fun ensureTempSchema(): String {
        val name = "pg_temp_$pid"
        if (tempSchema != null && db.hasSchema(name)) return name
        db.addSchemaIfMissing(name); db.addSchemaIfMissing("pg_toast_temp_$pid"); db.schemaOwners[name] = "postgres"; db.schemaOwners["pg_toast_temp_$pid"] = "postgres"; db.schemaGeneration.incrementAndGet(); pathCache = null          // also after a restore that dropped the schema; the server lists a toast schema beside each temporary one
        tempSchema = name
        return name
    }

    internal fun isOtherTemp(schema: String) = isTempSchema(schema) && schema != tempSchema

    /** The schema a name written in a query means: `pg_temp` is this session's temporary schema. */
    internal fun schemaFor(written: String): String = if (written == "pg_temp") tempSchema ?: "pg_temp" else written

    /** The server refuses another session's temporary tables by name, as it does when they are found. */
    internal fun <T : Relation> notOthersTemp(r: T): T { if (isOtherTemp(r.schema)) throw PgException("0A000", "cannot access temporary tables of other sessions"); return r }

    override fun currentSchemas(implicit: Boolean): List<String> {
        val entries = pathEntries(); val own = tempSchema
        val explicit = entries.mapNotNull { if (it == "pg_temp") own else if (db.hasSchema(it) && !isOtherTemp(it) && enforce.canUse(it)) it else null }
        if (!implicit) return explicit
        val out = ArrayList<String>()
        if (own != null && "pg_temp" !in entries) out += own
        if ("pg_catalog" !in entries) out += "pg_catalog"
        return out + explicit
    }
    override fun currentSchema(): String? = pathEntries().firstNotNullOfOrNull { if (it == "pg_temp") tempSchema else if (db.hasSchema(it) && !isOtherTemp(it) && enforce.canUse(it)) it else null }
    override fun relationVisible(oid: Long): Boolean {
        val rel: Relation = db.allTables().firstOrNull { db.oidOf(it) == oid } ?: db.allViews().firstOrNull { db.oidOf(it) == oid } ?: return true
        val path = relationPath()
        val i = path.indexOf(rel.schema)
        return i >= 0 && path.take(i).none { db.table(it, rel.name) != null || db.view(it, rel.name) != null }
    }
    override fun tempSchemaOid(): Long = tempSchema?.let { Catalogs.namespaceOid(it) } ?: 0L
    override fun isOtherTempSchemaOid(oid: Long): Boolean = db.schemaNames().any { isTempSchema(it) && it != tempSchema && Catalogs.namespaceOid(it) == oid }

    internal fun registerOnCommit(t: Table) { onCommitTables += t; undo += { onCommitTables.remove(t) } }

    /** What a COMMIT does to temporary tables: empties the ON COMMIT DELETE ROWS ones and drops the ON COMMIT DROP ones. */
    private fun runOnCommit() {
        if (onCommitTables.isEmpty()) return
        onCommitTables.removeAll { db.table(it.schema, it.name) !== it }
        val snap = snapshot()
        for (t in onCommitTables.toList()) if (t.onCommit == "DELETE") for (v in t.data.scan().filter { it.visibleTo(snap) }) dml.claim(t, v) { true }
        val drops = onCommitTables.filter { it.onCommit == "DROP" }
        if (drops.isNotEmpty()) { ddl.dropTable(S.DropTable(drops.map { QName(it.schema, it.name) }, false, cascade = true)); onCommitTables.removeAll(drops.toSet()) }
    }

    /** Removes every temporary object of this session (DISCARD TEMP, DISCARD ALL and the end of the session). */
    internal fun dropTempObjects() {
        val sch = tempSchema ?: return
        db.dropAllIn(sch); onCommitTables.clear()
    }

    /** The schemas named in search_path, as written (`pg_temp` stands for the temporary schema) minus `$user`. */
    private fun pathEntries(): List<String> = (settings["search_path"] ?: "public").split(',').map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() && it != "\$user" }

    /** Where a relation name is looked up: this session's temporary schema first (unless search_path puts `pg_temp` elsewhere), then the search path. */
    internal fun relationPath(): List<String> {
        val own = tempSchema
        if (own == null) return searchPath()
        val entries = pathEntries()
        val out = ArrayList<String>()
        if ("pg_temp" !in entries) out += own
        for (e in entries) { if (e == "pg_temp") out += own else if (db.hasSchema(e) && !isOtherTemp(e) && enforce.canUse(e)) out += e }
        return out
    }

    /** The schema an existing object is looked up in: the one named, or the first of the search path that holds an object of that name. */
    internal fun schemaOf(n: QName): String = (n.schema?.let(::schemaFor) ?: relationPath().let { path -> path.firstOrNull { sch -> db.table(sch, n.name) != null || db.view(sch, n.name) != null || db.sequence(sch, n.name) != null || db.enumTypeIn(sch, n.name) != null || db.domainIn(sch, n.name) != null } ?: searchPath().firstOrNull() ?: "public" })          // nothing found: functions and types are never in the temporary schema.also { if (!db.hasSchema(it)) throw PgException(SqlState.INVALID_SCHEMA_NAME, "schema \"$it\" does not exist") }

    internal fun tableOf(n: QName): Table {
        val schema = schemaOf(n)
        if (db.table(schema, n.name) == null && db.view(schema, n.name) != null)
            throw PgException("55000", "cannot change view \"${n.name}\"").also { it.detail = "Views are read-only here: Lethe has no updatable views yet." }
        return db.table(schema, n.name)?.let { notOthersTemp(it) } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist")
    }

    /** Finds a relation to read: a schema-qualified name directly, otherwise pg_catalog first (as Postgres's implicit search path) then public. */
    internal fun relationOf(n: QName): Relation {
        if (n.schema != null) {
            val sch = schemaFor(n.schema!!)
            if (sch == "pg_temp") throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist")
            if (!db.hasSchema(sch)) throw PgException(SqlState.INVALID_SCHEMA_NAME, "schema \"${n.schema}\" does not exist")
            enforce.requireSchema(sch, 'U')
            return Catalogs.relation(sch, n.name) ?: db.table(sch, n.name)?.let { notOthersTemp(it) } ?: db.view(sch, n.name)?.let { notOthersTemp(it) } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist")
        }
        return relationPath().takeIf { tempSchema != null && "pg_temp" !in pathEntries() }?.firstNotNullOfOrNull { sch -> if (isTempSchema(sch)) db.table(sch, n.name) ?: db.view(sch, n.name) else null } ?: Catalogs.relation("pg_catalog", n.name) ?: relationPath().firstNotNullOfOrNull { sch -> db.table(sch, n.name) ?: db.view(sch, n.name) } ?: throw PgException(SqlState.UNDEFINED_TABLE, "relation \"$n\" does not exist")
    }
}
