// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import com.dylibso.chicory.runtime.ExportFunction
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Machine
import com.dylibso.chicory.wasi.WasiPreview1
import com.dylibso.chicory.wasm.ChicoryException
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.FunctionImport
import com.dylibso.chicory.wasm.types.ValType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.function.Function

/**
 * The PostgreSQL parser as WebAssembly (ADR 0020): libpg_query 16 and 17 compiled by tools/wasm/build-wasm.sh, translated to ordinary classes at build time
 * by the chicory compiler plugin, run by the pure-Java Chicory runtime. No native code, so no JDK native-access warning and no platform list.
 *
 * A module instance is single-threaded, so each major keeps a bounded pool (`-Dlethe.parser.pool`, default the CPU count up to 4: each instance holds about 8 MB of heap, measured) of instances created
 * on demand. A thread waits on a semaphore for a free instance (interruptibly: an interrupt restores the flag and surfaces as
 * [ParserResourceException.Kind.INTERRUPTED]). An instance that traps or runs out of memory is discarded, never reused, and an instance is recycled after
 * [MAX_PARSES] parses or when its linear memory (which WebAssembly never shrinks) has grown past [MAX_MEMORY_PAGES].
 */
internal object WasmParser : ParserBackend {
    override val name: String = "wasm"

    private const val CHICORY_VERSION = "1.7.5"
    private const val MAX_PARSES = 50_000
    private const val MAX_MEMORY_PAGES = 1024 // 64 MiB of 64 KiB pages
    // wasm32 `long` is 32 bits; the module is built with FETCH_ALL = LONG_MIN (tools/wasm/build-wasm.sh) and the native value is restored here
    private const val FETCH_ALL_32 = "\"howMany\":-2147483648"
    private const val FETCH_ALL_64 = "\"howMany\":9223372036854775807"
    private const val ERROR_PREFIX = "{\"lethe_error\":"

    private const val BIG_STACK_FROM = 1_000
    private val bigStack = java.util.concurrent.ThreadPoolExecutor(0, 64, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue()) { r ->
        Thread(null, r, "lethe-parser", 256L * 1024 * 1024).also { it.isDaemon = true }
    }

    private val pools = ConcurrentHashMap<Int, Pool>()

    override fun parse(sql: String, major: Int): ParserResult = pools.computeIfAbsent(major) { Pool(it) }.run("lethe_parse", sql)
    override fun parsePlpgsql(sql: String, major: Int): ParserResult = pools.computeIfAbsent(major) { Pool(it) }.run("lethe_parse_plpgsql", sql)

    private class Longjmp : RuntimeException(null, null, false, false)

    private class Slot(val instance: Instance) {
        val memory = instance.memory()
        val malloc: ExportFunction = instance.export("malloc")
        val free: ExportFunction = instance.export("free")
        val release: ExportFunction = instance.export("lethe_free")
        val functions = HashMap<String, ExportFunction>()
        var parses = 0
        fun function(name: String): ExportFunction = functions.getOrPut(name) { instance.export(name) }
        fun worn() = parses >= MAX_PARSES || memory.pages() > MAX_MEMORY_PAGES
    }

    private class Pool(val major: Int) {
        private val module: WasmModule
        private val machine: Function<Instance, Machine>
        private val idle = ConcurrentLinkedQueue<Slot>()
        private val permits = Semaphore(Integer.getInteger("lethe.parser.pool", Runtime.getRuntime().availableProcessors().coerceIn(1, 4)).coerceAtLeast(1))

        init {
            val holder = try { Class.forName("com.sunbeamforce.lethe.sql.wasm.Pg${major}Parser") } catch (e: ClassNotFoundException) {
                throw IllegalStateException("The WebAssembly parser for PostgreSQL $major is not part of this build (supported: 16, 17, 18 and 19).", e)
            }
            module = holder.getMethod("load").invoke(null) as WasmModule
            @Suppress("UNCHECKED_CAST")
            machine = Function { inst -> holder.getMethod("create", Instance::class.java).invoke(null, inst) as Machine }
        }

        fun run(function: String, sql: String): ParserResult {
            try { permits.acquire() } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ParserResourceException(ParserResourceException.Kind.INTERRUPTED, "interrupted while waiting for a parser instance", e)
            }
            // The module recurses on the JVM stack, and how deep that can go depends on the calling thread's stack and on how warm the JIT is. Short
            // statements cannot nest deeply and run on the caller; long ones run on a thread with a large stack, which then owns the permit and the instance.
            if (sql.length <= BIG_STACK_FROM) return attempt(function, sql)
            val task = try { bigStack.submit<ParserResult> { attempt(function, sql) } } catch (e: Throwable) { permits.release(); throw e }
            try { return task.get() } catch (e: InterruptedException) {
                Thread.currentThread().interrupt() // the parse finishes on its own thread and returns its instance; only this caller gives up
                throw ParserResourceException(ParserResourceException.Kind.INTERRUPTED, "interrupted while parsing", e)
            } catch (e: java.util.concurrent.ExecutionException) { throw (e.cause ?: e) }
        }

        /** Runs one parse holding a permit (released here) and returns the instance to the pool unless it is worn out or failed. */
        private fun attempt(function: String, sql: String): ParserResult {
            var slot: Slot? = null
            try {
                slot = idle.poll() ?: newSlot()
                val text = parseWith(slot, function, sql)
                slot.parses++
                if (!slot.worn()) idle.add(slot)
                slot = null
                return decode(text)
            } catch (e: ParserResourceException) {
                throw e
            } catch (e: LinkageError) {
                // only reachable in an unshaded build (the published jar embeds a relocated Chicory, ADR 0021): a different Chicory on the class path wins over the one this build needs
                val where = runCatching { Instance::class.java.protectionDomain.codeSource.location.toString() }.getOrDefault("unknown location")
                throw IllegalStateException("The WebAssembly parser needs Chicory ${CHICORY_VERSION} (com.dylibso.chicory:runtime, wasm, wasi, log) but the class path holds an incompatible one (loaded from $where): ${e.javaClass.simpleName} ${e.message}. Align the version in your build (dependencyManagement) or use -Dlethe.parser=native with lethe-parser-native.", e)
            } catch (e: Throwable) {
                if (generateSequence<Throwable>(e) { it.cause }.any { it is StackOverflowError || it.message?.let { m -> m.contains("call stack exhausted") || m.contains("out of bounds memory access") } == true })
                    throw ParserResourceException(ParserResourceException.Kind.STACK_DEPTH, "stack depth limit exceeded", e)
                // (an out-of-bounds access in the module is what a deep recursion past its own 1 MB shadow stack looks like)
                // a trap, an out-of-memory in the module or a failed instance start: the instance may be inconsistent, so it is dropped
                throw ParserResourceException(ParserResourceException.Kind.OUT_OF_RESOURCES, "the WebAssembly parser failed (${e.javaClass.simpleName}: ${e.message}); input of ${sql.length} characters", e)
            } finally { permits.release() }
        }

        private fun parseWith(slot: Slot, function: String, sql: String): String {
            val bytes = sql.toByteArray(Charsets.UTF_8)
            val input = slot.malloc.apply((bytes.size + 1).toLong())[0].toInt()
            if (input == 0) throw OutOfMemoryError("malloc of ${bytes.size + 1} bytes failed in the parser module")
            try {
                slot.memory.write(input, bytes)
                slot.memory.write(input + bytes.size, byteArrayOf(0))
                val out = slot.function(function).apply(input.toLong())[0].toInt()
                try { return slot.memory.readCString(out, Charsets.UTF_8) } finally { slot.release.apply(out.toLong()) }
            } finally { slot.free.apply(input.toLong()) }
        }

        private fun decode(text: String): ParserResult {
            if (!text.startsWith(ERROR_PREFIX)) return ParserResult.ok(if (text.contains(FETCH_ALL_32)) text.replace(FETCH_ALL_32, FETCH_ALL_64) else text)
            val e = JsonReader.parse(text)["lethe_error"]!!
            fun str(key: String) = e[key]?.str?.takeIf { it.isNotEmpty() }
            fun int(key: String) = (e[key] as? Json.Num)?.int ?: 0
            return ParserResult.failure(ParserError(e["message"]?.str ?: "", int("cursorpos"), int("lineno"), str("context"), str("funcname"), str("filename")))
        }

        private fun newSlot(): Slot {
            val wasi = WasiPreview1.builder().build()
            val imports = ImportValues.builder().addFunction(*wasi.toHostFunctions())
            imports.addFunction(HostFunction("env", "emscripten_notify_memory_growth", com.dylibso.chicory.wasm.types.FunctionType.of(listOf(ValType.I32), listOf())) { _, _ -> null })
            imports.addFunction(HostFunction("env", "_emscripten_throw_longjmp", com.dylibso.chicory.wasm.types.FunctionType.of(listOf(), listOf())) { _, _ -> throw Longjmp() })
            // emscripten's setjmp/longjmp support: every call that may longjmp goes through an imported invoke_<signature> that catches it
            for (import in module.importSection().stream().toList()) {
                if (import !is FunctionImport || !import.name().startsWith("invoke_")) continue
                val returns = import.name()[7] != 'v'
                imports.addFunction(HostFunction("env", import.name(), module.typeSection().getType(import.typeIndex())) { inst, args ->
                    val sp = inst.export("emscripten_stack_get_current").apply()[0]
                    try {
                        val target = inst.table(0).requiredRef(args[0].toInt())
                        val r = inst.machine.call(target, args.copyOfRange(1, args.size))
                        if (returns) r else null
                    } catch (e: Longjmp) {
                        inst.export("_emscripten_stack_restore").apply(sp)
                        inst.export("setThrew").apply(1, 0)
                        if (returns) longArrayOf(0) else null
                    }
                })
            }
            val instance = Instance.builder(module).withImportValues(imports.build()).withMachineFactory(machine).build()
            instance.export("_initialize").apply()
            return Slot(instance)
        }
    }
}
