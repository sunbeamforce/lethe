// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

import com.sunbeamforce.lethe.engine.ColumnInfo
import com.sunbeamforce.lethe.engine.Cloning
import com.sunbeamforce.lethe.engine.Database
import com.sunbeamforce.lethe.engine.DatabaseHost
import com.sunbeamforce.lethe.engine.Engine
import com.sunbeamforce.lethe.engine.EngineSession
import com.sunbeamforce.lethe.engine.Prepared
import com.sunbeamforce.lethe.engine.Result
import com.sunbeamforce.lethe.engine.types.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger

/**
 * A PostgreSQL wire protocol v3 server for one in-memory [Engine]: simple and extended query, text and binary formats, loopback only,
 * `trust` authentication (any user and password are accepted; this is a test database, ADR 0004b). One platform thread per connection.
 * Use port 0 for a free port.
 */
/** What one statement did, as seen by a [StatementRecorder]: the SQL, its parameters as text, and the outcome (rows as text, a command tag, or an error). */
internal data class RecordedStatement(val database: String, val connection: Int, val sql: String, val params: List<String?>, val columns: List<String>, val rows: List<List<String?>>?, val tag: String?, val sqlState: String?, val paramTypes: List<Int> = emptyList())

internal fun interface StatementRecorder { fun record(s: RecordedStatement) }

public class LetheServer internal constructor(internal val engine: Engine, port: Int = 0, bindAddress: InetAddress = InetAddress.getLoopbackAddress(), private val autoCreateDatabases: Boolean = true) : AutoCloseable {
    /** A server on [port] (0 picks a free one), loopback only unless [bindAddress] says otherwise; a connection to an unknown database creates it when [autoCreateDatabases] is set (test convenience; Postgres would refuse). */
    public constructor(port: Int = 0, bindAddress: InetAddress = InetAddress.getLoopbackAddress(), autoCreateDatabases: Boolean = true) : this(Engine(), port, bindAddress, autoCreateDatabases)

    /** All databases by name; [engine] is the default one (`lethe`). */
    private val engines = java.util.concurrent.ConcurrentHashMap<String, Engine>().also { it["lethe"] = engine }

    /** What a session asks of the server for `CREATE DATABASE` and `DROP DATABASE`. */
    private val host = object : DatabaseHost {
        override fun createDatabase(name: String, template: String?) {
            if (engines.containsKey(name)) throw PgException("42P04", "database \"$name\" already exists")
            val src = if (template == null) null else engines[template] ?: throw PgException("3D000", "template database \"$template\" does not exist")
            val e = Engine(if (src == null) Database(name) else Cloning.clone(src.database, name)).also { it.host = this }
            if (engines.putIfAbsent(name, e) != null) throw PgException("42P04", "database \"$name\" already exists")
        }

        override fun dropDatabase(name: String, ifExists: Boolean, force: Boolean) {
            if (engines.remove(name) == null && !ifExists) throw PgException("3D000", "database \"$name\" does not exist")
        }
    }
    init { engine.host = host }

    private fun engineFor(name: String): Engine = engines[name] ?: if (autoCreateDatabases) engines.computeIfAbsent(name) { Engine(Database(name)).also { it.host = host } } else throw PgException("3D000", "database \"$name\" does not exist")

    /** The database called [name] (created empty when it does not exist yet and [autoCreateDatabases] is set). */
    internal fun database(name: String = "lethe"): Database = engineFor(name).database

    private val trace = System.getProperty("lethe.trace") != null
    private val socket = ServerSocket(port, 64, bindAddress)
    public val port: Int get() = socket.localPort
    public val jdbcUrl: String get() = "jdbc:postgresql://127.0.0.1:$port/lethe"
    private val pids = AtomicInteger(1000)
    private val connections = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())
    @Volatile private var closed = false
    /** Shadow-proxy hook: called after every statement (simple or extended protocol) with its outcome. */
    private val recordPath: String? = System.getProperty("lethe.record")
    private val recordSeq: Int = if (recordPath != null) RecordingFile.nextServer() else 0
    @Volatile internal var recorder: StatementRecorder? = recordPath?.let { RecordingFile.recorder(it, recordSeq) }
    /** Marks a point of the recording that is not a statement: `mark` (the migrated state to return to) and `reset` (the data was restored to it). */
    internal fun recordEvent(kind: String, database: String) { recordPath?.let { RecordingFile.event(it, recordSeq, kind, database) } }

    init {
        Thread({
            while (!closed) {
                val c = try { socket.accept() } catch (e: Exception) { break }
                connections += c
                Thread { Connection(c).run() }.also { it.isDaemon = true; it.name = "lethe-conn-${c.port}" }.start()
            }
        }, "lethe-acceptor").also { it.isDaemon = true }.start()
    }

    override fun close() { closed = true; runCatching { socket.close() }; connections.forEach { runCatching { it.close() } } }

    private val byPid = java.util.concurrent.ConcurrentHashMap<Int, Connection>()

    private class PreparedStatement(val sql: String, val prepared: Prepared?)
    private class Portal(val stmt: PreparedStatement, val params: List<Any?>, val resultFormats: IntArray) { var result: Result? = null; var sent = 0 }

    private inner class Connection(val sock: Socket) {
        val pid: Int get() = session.pid
        val inp = DataInputStream(sock.getInputStream().buffered(65536))
        val out = DataOutputStream(sock.getOutputStream().buffered(65536))
        lateinit var session: EngineSession
        val statements = HashMap<String, PreparedStatement>()
        val portals = HashMap<String, Portal>()
        var skipUntilSync = false

        fun msg(type: Char, body: ByteArray = ByteArray(0)) { out.writeByte(type.code); out.writeInt(body.size + 4); out.write(body) }
        fun cstr(s: String) = s.toByteArray(UTF_8) + 0
        fun body(f: DataOutputStream.() -> Unit): ByteArray { val b = ByteArrayOutputStream(); DataOutputStream(b).f(); return b.toByteArray() }
        /** Serialises everything written to the client: the connection's own replies and notifications pushed from other sessions' threads. */
        val ioLock = java.util.concurrent.locks.ReentrantLock()
        /** The key a CancelRequest must present together with the pid. */
        val secret: Int = java.security.SecureRandom().nextInt()

        /** Writes the notifications delivered to this session (never inside a transaction block: they wait until it ends). */
        fun sendNotifications() {
            if (session.transactionStatus != 'I') return
            for (n in session.drainNotifications()) msg('A', body { writeInt(n.senderPid); write(cstr(n.channel)); write(cstr(n.payload)) })
        }
        /** Called from another session's thread: sends at once if this connection is idle, otherwise the connection's own next ReadyForQuery does. */
        fun wake() {
            if (!ioLock.tryLock()) return
            try { if (session.transactionStatus == 'I' && !session.inbox.isEmpty()) { sendNotifications(); out.flush() } } catch (e: Exception) { /* connection is going away */ } finally { ioLock.unlock() }
        }
        /** NoticeResponse messages for what RAISE NOTICE / WARNING queued during the statement. */
        fun sendNotices() {
            for (n in session.drainNotices()) msg('N', body {
                write('S'.code); write(cstr(n.severity)); write('V'.code); write(cstr(n.severity)); write('C'.code); write(cstr(n.sqlState)); write('M'.code); write(cstr(n.message))
                n.detail?.let { write('D'.code); write(cstr(it)) }; n.hint?.let { write('H'.code); write(cstr(it)) }; write(0)
            })
        }
        fun ready() { session.endImplicit(true)?.let { error(it) }; sendNotices(); sendNotifications(); msg('Z', byteArrayOf(session.transactionStatus.code.toByte())); out.flush() }

        /** An error before the session exists (login refused): FATAL, flushed, and the connection is closed by the caller. */
        fun fatal(e: PgException) {
            msg('E', body { for ((k, v) in e.errorFields()) { writeByte(k.code); write(cstr(if (k == 'S' || k == 'V') "FATAL" else v)) }; writeByte(0) })
            out.flush()
        }

        fun error(e: Throwable) {
            val pg = e as? PgException ?: PgException("XX000", "internal error: ${e.javaClass.simpleName}: ${e.message} at ${e.stackTrace.take(3).joinToString(" <- ")}").also { if (trace) e.printStackTrace(System.out) }
            if (trace) println("LETHETRACE error ${pg.sqlState}: ${pg.message}")
            msg('E', body { for ((k, v) in pg.errorFields()) { writeByte(k.code); write(cstr(v)) }; writeByte(0) })
        }

        fun typmod(t: PgType): Int = when (t) {
            is VarcharType -> t.limit?.plus(4) ?: -1
            is CharType -> t.limit?.plus(4) ?: -1
            is NumericType -> t.precision.let { p -> if (p == null) -1 else (((p shl 16) or (t.scale ?: 0)) + 4) }
            else -> -1
        }

        fun rowDescription(cols: List<ColumnInfo>, formats: IntArray) = msg('T', body {
            writeShort(cols.size)
            cols.forEachIndexed { i, c ->
                write(cstr(c.name)); writeInt(0); writeShort(0); writeInt(c.type.oid); writeShort(c.type.typlen); writeInt(typmod(c.type))
                writeShort(formatAt(formats, i))
            }
        })

        fun formatAt(formats: IntArray, i: Int) = if (formats.isEmpty()) 0 else formats[if (formats.size == 1) 0 else i]

        fun dataRow(cols: List<ColumnInfo>, row: Array<Any?>, formats: IntArray) = msg('D', body {
            writeShort(row.size)
            row.forEachIndexed { i, v ->
                if (v == null) writeInt(-1) else {
                    val t = cols[i].type
                    val bytes = if (formatAt(formats, i) == 1) t.encode(v) else t.format(v, session.session).toByteArray(UTF_8)
                    writeInt(bytes.size); write(bytes)
                }
            }
        })

        fun run() {
            try {
                if (!startup()) return
                while (true) {
                    val type = try { inp.readByte().toInt().toChar() } catch (e: EOFException) { return }
                    val len = inp.readInt() - 4; val data = ByteArray(len); inp.readFully(data); val b = ByteBuffer.wrap(data)
                    if (type == 'X') return
                    if (skipUntilSync && type != 'S') continue
                    ioLock.lock()
                    try {
                        when (type) {
                            'Q' -> simple(String(data, 0, len - 1, UTF_8))
                            'P' -> { parse(b); }
                            'B' -> bind(b)
                            'D' -> describe(b)
                            'E' -> execute(b)
                            'F' -> fastpath(b)
                            'C' -> { val kind = b.get().toInt().toChar(); val name = cs(b); if (kind == 'S') statements.remove(name) else portals.remove(name); msg('3') }
                            'H' -> out.flush()
                            'S' -> { skipUntilSync = false; ready() }
                            else -> throw PgException("08P01", "unsupported frontend message type '$type'")
                        }
                    } catch (e: Exception) {
                        session.endImplicit(false)
                        error(e)
                        if (type == 'Q' || type == 'F') ready() else { skipUntilSync = true; out.flush() }
                    } finally { ioLock.unlock() }
                    // something may have arrived after this message's ReadyForQuery was written and before the lock was released: push it now
                    if (!session.inbox.isEmpty()) wake()
                }
            } catch (e: Exception) { if (trace) println("LETHETRACE connection ended: $e") } finally { connections -= sock; if (this::session.isInitialized) { byPid.remove(pid, this); session.close() }; runCatching { sock.close() } }
        }

        fun cs(b: ByteBuffer): String { val s = ByteArrayOutputStream(); while (true) { val c = b.get(); if (c.toInt() == 0) break; s.write(c.toInt()) }; return String(s.toByteArray(), UTF_8) }

        fun startup(): Boolean {
            while (true) {
                val len = inp.readInt(); val code = inp.readInt()
                if (code == 80877103 || code == 80877104) { out.writeByte('N'.code); out.flush(); continue }   // no SSL / GSS encryption
                if (code == 80877102) {                                                                        // cancel request: stop the statement the named backend is running
                    val rest = ByteArray(len - 8); inp.readFully(rest); val bb = ByteBuffer.wrap(rest)
                    val pid = bb.int; val key = bb.int
                    byPid[pid]?.takeIf { it.secret == key }?.session?.requestCancel()
                    return false
                }
                val rest = ByteArray(len - 8); inp.readFully(rest)
                val params = String(rest, UTF_8).split('\u0000').chunked(2).filter { it.size == 2 && it[0].isNotEmpty() }.associate { it[0] to it[1] }
                session = engineFor(params["database"] ?: params["user"] ?: "lethe").connect()
                session.userName = params["user"] ?: "lethe"; session.databaseName = params["database"] ?: session.userName
                session.applyStartup(params)
                if (session.passwordRequired()) {
                    msg('R', body { writeInt(3) }); out.flush()          // cleartext password request
                    val type = inp.readByte().toInt().toChar(); val plen = inp.readInt() - 4; val pb = ByteArray(plen); inp.readFully(pb)
                    val given = if (type == 'p') String(pb, 0, maxOf(0, pb.size - 1), UTF_8) else ""
                    session.passwordRefusal(given)?.let { fatal(it); return false }
                }
                session.startupRefusal()?.let { fatal(it); return false }
                msg('R', body { writeInt(0) })
                val status = linkedMapOf("server_version" to session.engine.version.text, "server_encoding" to "UTF8", "client_encoding" to "UTF8", "DateStyle" to "ISO, MDY", "TimeZone" to (session.settings["timezone"] ?: "UTC"),
                    "integer_datetimes" to "on", "standard_conforming_strings" to "on", "IntervalStyle" to "postgres", "is_superuser" to "on", "session_authorization" to (params["user"] ?: "lethe"), "application_name" to (params["application_name"] ?: ""))
                for ((k, v) in status) msg('S', cstr(k) + cstr(v))
                msg('K', body { writeInt(pid); writeInt(secret) })
                byPid[pid] = this; session.terminator = { runCatching { sock.close() } }; session.statementDeallocator = { n -> if (n == null) { statements.clear(); true } else statements.remove(n) != null }; ready(); session.notificationWaker = { wake() }; return true
            }
        }

        /** COPY TO STDOUT: CopyOutResponse, the lines as CopyData, CopyDone, then the command tag. */
        fun copyOut(r: Result.CopyOut) {
            msg('H', body { writeByte(0); writeShort(r.columns.size); repeat(r.columns.size) { writeShort(0) } })
            r.lines.forEach { msg('d', it) }
            msg('c')
            msg('C', cstr(r.tag))
        }

        /** COPY FROM STDIN: CopyInResponse, then CopyData until CopyDone (or CopyFail); the engine loads what arrived and the command completes. */
        fun copyIn(r: Result.CopyIn) {
            msg('G', body { writeByte(0); writeShort(r.columnCount); repeat(r.columnCount) { writeShort(0) } })
            out.flush()
            val data = ByteArrayOutputStream()
            while (true) {
                val type = inp.readByte().toInt().toChar(); val len = inp.readInt() - 4; val bytes = ByteArray(len); inp.readFully(bytes)
                when (type) {
                    'd' -> data.write(bytes)
                    'c' -> break
                    'f' -> { session.copyAborted(); throw PgException("57014", "COPY from stdin failed: ${String(bytes, 0, maxOf(0, bytes.size - 1), UTF_8)}") }
                    'H', 'S' -> {}                                  // Flush and Sync may arrive mid-copy and are ignored
                    'X' -> throw EOFException()
                    else -> throw PgException("08P01", "unexpected message type 0x%02x during COPY from standard input".format(type.code))
                }
            }
            val done = session.completeCopyIn(r, data.toByteArray())
            msg('C', cstr(done.tag))
        }

        fun sendResult(r: Result, formats: IntArray, describe: Boolean) {
            when (r) {
                is Result.CopyIn, is Result.CopyOut -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "COPY is only supported with the simple query protocol")
                is Result.Rows -> { if (describe) rowDescription(r.columns, formats); r.rows.forEach { dataRow(r.columns, it, formats) } }
                is Result.Command -> if (r.tag == "EMPTY") { msg('I'); return }
            }
            msg('C', cstr(r.tag))
        }

        fun record(sql: String, params: List<String?>, r: Result?, e: Throwable?, paramTypes: List<Int> = emptyList()) {
            val rec = recorder ?: return
            val cols = (r as? Result.Rows)?.columns
            val rows = (r as? Result.Rows)?.rows?.map { row -> row.mapIndexed { i, v -> v?.let { cols!![i].type.format(it, session.session) } } }
            rec.record(RecordedStatement(session.databaseName, pid, sql, params, cols?.map { it.name } ?: emptyList(), rows, r?.tag, (e as? PgException)?.sqlState ?: if (e != null) "XX000" else null, paramTypes))
        }

        fun simple(sql: String) {
            if (trace) println("LETHETRACE simple: ${sql.take(2500)}")
            try { session.execute(sql) { r -> record(sql, emptyList(), r, null); when (r) { is Result.CopyOut -> copyOut(r); is Result.CopyIn -> copyIn(r); else -> sendResult(r, IntArray(0), true) } } } catch (e: Exception) { record(sql, emptyList(), null, e); error(e) }
            ready()
        }

        fun parse(b: ByteBuffer) {
            val name = cs(b); val sql = cs(b); val n = b.short.toInt(); val oids = IntArray(n) { b.int }
            if (trace) println("LETHETRACE parse[$name]: ${sql.take(2500)}")
            val types = oids.map { if (it == 0) null else PgTypes.byOid(it) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type with OID $it does not exist") }
            statements[name] = PreparedStatement(sql, session.prepare(sql, types))
            msg('1')
        }

        fun bind(b: ByteBuffer) {
            val portal = cs(b); val stmtName = cs(b)
            val st = statements[stmtName] ?: throw PgException("26000", "prepared statement \"$stmtName\" does not exist")
            val prepared = st.prepared!!
            val nf = b.short.toInt(); val fmts = IntArray(nf) { b.short.toInt() }
            val np = b.short.toInt()
            if (np != prepared.paramTypes.size) throw PgException("08P01", "bind message supplies $np parameters, but prepared statement \"$stmtName\" requires ${prepared.paramTypes.size}")
            val params = ArrayList<Any?>(np)
            for (i in 0 until np) {
                val l = b.int
                if (l < 0) { params += null; continue }
                val bytes = ByteArray(l); b.get(bytes)
                val t = prepared.paramTypes[i]
                params += try { if (formatAt(fmts, i) == 1) t.decode(bytes) else session.reading { t.parse(String(bytes, UTF_8), session.session) } }
                catch (e: PgException) { throw e } catch (e: Exception) { throw PgException("22P03", "incorrect binary data format in bind parameter ${i + 1}") }
            }
            val nr = b.short.toInt(); portals[portal] = Portal(st, params, IntArray(nr) { b.short.toInt() })
            msg('2')
        }

        /** The wire protocol's FunctionCall message, which the driver uses for large objects (`lo_creat`, `loread`, ...): only the large object functions are known; the reply is FunctionCallResponse, then ReadyForQuery. */
        fun fastpath(b: ByteBuffer) {
            val oid = b.int.toLong() and 0xFFFFFFFFL
            val nf = b.short.toInt(); val fmts = IntArray(nf) { b.short.toInt() }
            val na = b.short.toInt()
            val fn = com.sunbeamforce.lethe.engine.LargeObjectFunctions.byOid(oid) ?: throw PgException("42883", "function with OID $oid does not exist")
            if (na != fn.args.size) throw PgException("08P01", "function call message contains $na arguments but function requires ${fn.args.size}")
            val args = arrayOfNulls<Any?>(na)
            for (i in 0 until na) {
                val l = b.int
                if (l < 0) continue
                val bytes = ByteArray(l); b.get(bytes)
                val t = fn.args[i]
                args[i] = if (formatAt(fmts, i) == 1) t.decode(bytes) else session.reading { t.parse(String(bytes, UTF_8), session.session) }
            }
            val resultFormat = b.short.toInt()
            session.beginImplicit()
            val value = if (args.any { it == null }) null else com.sunbeamforce.lethe.engine.LargeObjectFunctions.invoke(session, fn.name, args)
            msg('V', body {
                if (value == null) writeInt(-1)
                else { val bytes = if (resultFormat == 1) fn.result.encode(value) else fn.result.format(value, session.session).toByteArray(UTF_8); writeInt(bytes.size); write(bytes) }
            })
            ready()
        }

        fun describe(b: ByteBuffer) {
            val kind = b.get().toInt().toChar(); val name = cs(b)
            if (kind == 'S') {
                val st = statements[name] ?: throw PgException("26000", "prepared statement \"$name\" does not exist")
                val p = st.prepared!!
                msg('t', body { writeShort(p.paramTypes.size); p.paramTypes.forEach { writeInt(it.oid) } })
                if (p.columns == null) msg('n') else rowDescription(p.columns!!, IntArray(0))
            } else {
                val pt = portals[name] ?: throw PgException("34000", "portal \"$name\" does not exist")
                val cols = pt.stmt.prepared!!.columns
                if (cols == null) msg('n') else rowDescription(cols, pt.resultFormats)
            }
        }

        fun paramText(t: PgType, v: Any?): String? = v?.let { t.format(it, session.session) }

        fun execute(b: ByteBuffer) {
            val name = cs(b); val maxRows = b.int
            val pt = portals[name] ?: throw PgException("34000", "portal \"$name\" does not exist")
            if (trace) println("LETHETRACE execute[$name]: ${pt.stmt.sql.take(2500)} params=${pt.params}")
            val fresh = pt.result == null
            if (fresh) session.beginImplicit()        // everything up to the next Sync is one transaction unless the client opened a block
            val r = pt.result ?: try { session.execute(pt.stmt.prepared!!, pt.params).also { pt.result = it } } catch (e: Exception) { record(pt.stmt.sql, pt.params.mapIndexed { i, v -> paramText(pt.stmt.prepared!!.paramTypes[i], v) }, null, e, pt.stmt.prepared!!.paramTypes.map { it.oid }); throw e }
            if (fresh) record(pt.stmt.sql, pt.params.mapIndexed { i, v -> paramText(pt.stmt.prepared!!.paramTypes[i], v) }, r, null, pt.stmt.prepared!!.paramTypes.map { it.oid })
            if (r is Result.Rows && maxRows > 0) {
                val end = minOf(r.rows.size, pt.sent + maxRows)
                for (i in pt.sent until end) dataRow(r.columns, r.rows[i], pt.resultFormats)
                pt.sent = end
                if (end < r.rows.size) { msg('s'); return }
                msg('C', cstr(r.tag)); return
            }
            sendResult(r, pt.resultFormats, false)
        }
    }
}
