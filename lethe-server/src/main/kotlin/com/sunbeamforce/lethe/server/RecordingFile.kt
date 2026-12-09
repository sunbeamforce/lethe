// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

import java.io.File
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicInteger

/**
 * `-Dlethe.record=<file>`: every statement the server runs (with its parameters and outcome) is appended to the file as one JSON line, so an unmodified
 * application suite can be replayed afterwards on real PostgreSQL (the shadow run, Gate G2). One file can hold several servers of one JVM (a Spring test
 * run starts one per context); the `server` number tells them apart. Debug aid for the project's own evidence runs: not a stable API.
 */
internal object RecordingFile {
    private val serverSeq = AtomicInteger()
    private val writers = HashMap<String, PrintWriter>()

    fun nextServer(): Int = serverSeq.incrementAndGet()

    private fun writer(path: String): PrintWriter = synchronized(writers) {
        writers.getOrPut(path) { File(path).absoluteFile.also { it.parentFile?.mkdirs() }.let { PrintWriter(java.io.FileWriter(it, true), false) } }
    }

    fun recorder(path: String, server: Int): StatementRecorder {
        val w = writer(path)
        return StatementRecorder { s ->
            val line = buildString {
                append("{\"server\":").append(server).append(",\"database\":").append(q(s.database)).append(",\"connection\":").append(s.connection)
                append(",\"sql\":").append(q(s.sql)).append(",\"params\":").append(list(s.params))
                if (s.paramTypes.isNotEmpty()) append(",\"paramTypes\":").append(s.paramTypes.joinToString(",", "[", "]"))
                append(",\"columns\":").append(list(s.columns))
                append(",\"rows\":").append(s.rows?.joinToString(",", "[", "]") { list(it) } ?: "null")
                append(",\"tag\":").append(s.tag?.let(::q) ?: "null").append(",\"sqlState\":").append(s.sqlState?.let(::q) ?: "null").append('}')
            }
            synchronized(w) { w.println(line); w.flush() }
        }
    }

    fun event(path: String, server: Int, kind: String, database: String) { val w = writer(path); synchronized(w) { w.println("{\"server\":$server,\"database\":${q(database)},\"event\":\"$kind\"}"); w.flush() } }

    private fun list(v: List<String?>) = v.joinToString(",", "[", "]") { it?.let(::q) ?: "null" }

    private fun q(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n"); c == '\r' -> append("\\r"); c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code)); else -> append(c)
        }
        append('"')
    }
}
