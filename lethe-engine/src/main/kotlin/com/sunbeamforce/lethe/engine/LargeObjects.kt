// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** One large object: the bytes a client reads and writes through `lo_open`, `loread`, `lowrite` and friends (PostgreSQL keeps them in `pg_largeobject`, 2,048 bytes to a page). */
internal class LargeObject(val oid: Long, var owner: String) {
    @Volatile var data: ByteArray = ByteArray(0)

    @Synchronized fun read(offset: Long, length: Int): ByteArray {
        if (offset >= data.size || length <= 0) return ByteArray(0)
        val end = minOf(data.size.toLong(), offset + length).toInt()
        return data.copyOfRange(offset.toInt(), end)
    }

    /** Writes [bytes] at [offset]; a gap between the end and [offset] reads as zeros. */
    @Synchronized fun write(offset: Long, bytes: ByteArray) {
        if (offset + bytes.size > Int.MAX_VALUE) throw PgException("54000", "large object too large")
        val end = (offset + bytes.size).toInt()
        if (end > data.size) data = data.copyOf(end)
        System.arraycopy(bytes, 0, data, offset.toInt(), bytes.size)
    }

    @Synchronized fun truncate(length: Long) {
        if (length < 0 || length > Int.MAX_VALUE) throw PgException("22023", "invalid large object truncation target: $length")
        data = if (length.toInt() <= data.size) data.copyOf(length.toInt()) else data.copyOf(length.toInt())
    }
}

/** The large objects of a database: oid to object. Changes are undone with the session's undo log when a transaction rolls back. */
internal class LargeObjectStore {
    internal val objects = java.util.concurrent.ConcurrentHashMap<Long, LargeObject>()
    fun get(oid: Long): LargeObject? = objects[oid]
    fun copyAll(): Map<Long, Pair<String, ByteArray>> = objects.mapValues { (_, o) -> o.owner to o.data.copyOf() }
    fun replaceAll(saved: Map<Long, Pair<String, ByteArray>>) { objects.clear(); for ((oid, v) in saved) objects[oid] = LargeObject(oid, v.first).also { it.data = v.second.copyOf() } }
}

/** A descriptor opened by `lo_open`: valid until the end of the transaction. */
internal class LoDescriptor(val obj: LargeObject, val canRead: Boolean, val canWrite: Boolean) { var position = 0L }

/**
 * The server's large object functions (`lo_creat`, `lo_open`, `loread`, ...), and the table the driver's fastpath call looks them up in. Descriptors belong to the
 * session and end with the transaction. Approximation, stated in docs/compat: data written by a transaction that has not committed is visible to other sessions.
 */
internal object LargeObjectFunctions {
    const val INV_WRITE = 0x20000
    const val INV_READ = 0x40000

    /** A built-in function reachable through the wire protocol's fastpath message: its oid, name and argument types. */
    class Fn(val oid: Long, val name: String, val result: PgType, val args: List<PgType>)

    val functions: List<Fn> = listOf(
        Fn(715, "lo_create", Oid, listOf(Oid)), Fn(952, "lo_open", Int4, listOf(Oid, Int4)), Fn(953, "lo_close", Int4, listOf(Int4)), Fn(954, "loread", Bytea, listOf(Int4, Int4)),
        Fn(955, "lowrite", Int4, listOf(Int4, Bytea)), Fn(956, "lo_lseek", Int4, listOf(Int4, Int4, Int4)), Fn(957, "lo_creat", Oid, listOf(Int4)), Fn(958, "lo_tell", Int4, listOf(Int4)),
        Fn(964, "lo_unlink", Int4, listOf(Oid)), Fn(1004, "lo_truncate", Int4, listOf(Int4, Int4)), Fn(3170, "lo_lseek64", Int8, listOf(Int4, Int8, Int4)), Fn(3171, "lo_tell64", Int8, listOf(Int4)),
        Fn(3172, "lo_truncate64", Int4, listOf(Int4, Int8)), Fn(3457, "lo_from_bytea", Oid, listOf(Oid, Bytea)), Fn(3458, "lo_get", Bytea, listOf(Oid)), Fn(3459, "lo_get", Bytea, listOf(Oid, Int8, Int4)),
        Fn(3460, "lo_put", Void, listOf(Oid, Int8, Bytea)),
    )
    private val names = functions.map { it.name }.toSet() + setOf("lo_import", "lo_export")
    fun byOid(oid: Long): Fn? = functions.firstOrNull { it.oid == oid }

    private fun notFound(oid: Long) = PgException(SqlState.UNDEFINED_OBJECT, "large object $oid does not exist")

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (name !in names) return null
        if (name == "lo_import" || name == "lo_export") throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "$name reads or writes files on the server and is not supported")
        val candidates = functions.filter { it.name == name && it.args.size == args.size }
        val fn = candidates.firstOrNull() ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        val bound = fn.args.mapIndexed { i, t -> a.coerce(args[i], t) }
        return BCall(fn.result, bound, true, name) { v, c -> invoke(c.env as EngineSession, fn.name, v) }
    }

    /** Runs one of the functions for [s]; also what the fastpath message calls. */
    fun invoke(s: EngineSession, name: String, v: Array<Any?>): Any? = when (name) {
        "lo_creat" -> create(s, 0L)
        "lo_create" -> create(s, v[0] as Long)
        "lo_open" -> open(s, v[0] as Long, v[1] as Int)
        "lo_close" -> { desc(s, v[0] as Int); s.loDescriptors.remove(v[0] as Int); 0 }
        "loread" -> { val d = desc(s, v[0] as Int); if (!d.canRead) throw PgException("55000", "large object descriptor ${v[0]} was not opened for reading"); val out = d.obj.read(d.position, maxOf(0, v[1] as Int)); d.position += out.size; out }
        "lowrite" -> { val d = desc(s, v[0] as Int); val bytes = v[1] as ByteArray; write(s, d, bytes); bytes.size }
        "lo_lseek" -> seek(s, v[0] as Int, (v[1] as Int).toLong(), v[2] as Int).also { if (it > Int.MAX_VALUE) throw PgException("22003", "lo_lseek result out of range for large-object descriptor ${v[0]}") }.toInt()
        "lo_lseek64" -> seek(s, v[0] as Int, v[1] as Long, v[2] as Int)
        "lo_tell" -> desc(s, v[0] as Int).position.also { if (it > Int.MAX_VALUE) throw PgException("22003", "lo_tell result out of range for large-object descriptor ${v[0]}") }.toInt()
        "lo_tell64" -> desc(s, v[0] as Int).position
        "lo_truncate" -> { truncate(s, v[0] as Int, (v[1] as Int).toLong()); 0 }
        "lo_truncate64" -> { truncate(s, v[0] as Int, v[1] as Long); 0 }
        "lo_unlink" -> unlink(s, v[0] as Long)
        "lo_from_bytea" -> create(s, v[0] as Long).also { oid -> val d = LoDescriptor(s.db.largeObjects.get(oid)!!, true, true); write(s, d, v[1] as ByteArray) }
        "lo_get" -> { val o = s.db.largeObjects.get(v[0] as Long) ?: throw notFound(v[0] as Long); check(s, o, false); if (v.size == 1) o.data.copyOf() else o.read(v[1] as Long, v[2] as Int) }
        "lo_put" -> { val o = s.db.largeObjects.get(v[0] as Long) ?: throw notFound(v[0] as Long); check(s, o, true); write(s, LoDescriptor(o, true, true).also { it.position = v[1] as Long }, v[2] as ByteArray); Unit }
        else -> throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name does not exist")
    }

    private fun check(s: EngineSession, o: LargeObject, write: Boolean) {
        val user = s.currentUserName()
        if (o.owner != user && !s.db.isSuper(user) && !s.db.inheritedRoles(user).contains(o.owner)) throw PgException("42501", "permission denied for large object ${o.oid}")
    }

    private fun create(s: EngineSession, wanted: Long): Long {
        val oid = if (wanted == 0L) generateSequence { s.db.allocateOid().toLong() }.first { s.db.largeObjects.get(it) == null } else wanted
        if (s.db.largeObjects.get(oid) != null) throw PgException(SqlState.UNIQUE_VIOLATION, "duplicate key value violates unique constraint \"pg_largeobject_metadata_oid_index\"").withDetail("Key (oid)=($oid) already exists.")
        s.db.largeObjects.objects[oid] = LargeObject(oid, s.currentUserName())
        s.db.noteWrite()
        s.undo += { s.db.largeObjects.objects.remove(oid) }
        return oid
    }

    private fun open(s: EngineSession, oid: Long, mode: Int): Int {
        val o = s.db.largeObjects.get(oid) ?: throw notFound(oid)
        check(s, o, mode and INV_WRITE != 0)
        var fd = 0; while (s.loDescriptors.containsKey(fd)) fd++
        s.loDescriptors[fd] = LoDescriptor(o, mode and INV_READ != 0 || mode and INV_WRITE == 0, mode and INV_WRITE != 0)
        return fd
    }

    private fun desc(s: EngineSession, fd: Int): LoDescriptor = s.loDescriptors[fd] ?: throw PgException(SqlState.UNDEFINED_OBJECT, "invalid large-object descriptor: $fd")

    /** Remembers the object's bytes so a rollback (of the transaction or a savepoint) restores them; consecutive writes to one object keep one copy. */
    private fun saveForUndo(s: EngineSession, o: LargeObject) {
        if (s.loLastSaved === o && s.loLastSavedUndoSize == s.undo.size) return
        val before = o.data.copyOf()
        s.undo += { o.data = before }
        s.loLastSaved = o; s.loLastSavedUndoSize = s.undo.size
    }

    private fun write(s: EngineSession, d: LoDescriptor, bytes: ByteArray) {
        if (!d.canWrite) throw PgException("55000", "large object descriptor was not opened for writing")
        s.checkWritable("large object write")
        saveForUndo(s, d.obj)
        d.obj.write(d.position, bytes); d.position += bytes.size
        s.db.noteWrite()
    }

    private fun seek(s: EngineSession, fd: Int, offset: Long, whence: Int): Long {
        val d = desc(s, fd)
        val target = when (whence) { 0 -> offset; 1 -> d.position + offset; 2 -> d.obj.data.size + offset; else -> throw PgException("22023", "invalid whence setting: $whence") }
        if (target < 0) throw PgException("22023", "invalid seek offset: $target")
        d.position = target
        return target
    }

    private fun truncate(s: EngineSession, fd: Int, length: Long) {
        val d = desc(s, fd)
        if (!d.canWrite) throw PgException("55000", "large object descriptor $fd was not opened for writing")
        saveForUndo(s, d.obj)
        d.obj.truncate(length); s.db.noteWrite()
    }

    private fun unlink(s: EngineSession, oid: Long): Int {
        val o = s.db.largeObjects.get(oid) ?: throw notFound(oid)
        if (o.owner != s.currentUserName() && !s.db.isSuper(s.currentUserName())) throw PgException("42501", "must be owner of large object $oid")
        s.db.largeObjects.objects.remove(oid); s.db.noteWrite()
        s.undo += { s.db.largeObjects.objects[oid] = o }
        return 1
    }
}
