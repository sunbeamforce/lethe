// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.parser.nativelib

import com.sun.jna.Platform
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Makes the native libraries available to JNA without paying JNA's default cost. By default JNA unpacks its own
 * `jnidispatch` library from the jar into a fresh temp directory on EVERY JVM start (measured: about 180 ms). Here both
 * jnidispatch and libpg_query are unpacked once into a persistent cache directory and JNA is pointed at it before
 * `com.sun.jna.Native` initialises (measured: JNA init about 30 ms, library load about 40 ms in total).
 *
 * Cache directory: `-Dlethe.native.dir`, else `~/.cache/lethe/natives/<versions>/<jna-platform>`, created with the user's default
 * permissions (native code is loaded from it, so it is as trustworthy as the user's home). If a library cannot be unpacked (for
 * example a read-only home), JNA falls back to its default behaviour.
 */
internal object NativeLibraries {
    @Volatile private var prepared = false

    private val os: String = Platform.RESOURCE_PREFIX.substringBefore('-')

    private fun dispatchName() = when (os) { "darwin" -> "libjnidispatch.jnilib"; "win32" -> "jnidispatch.dll"; else -> "libjnidispatch.so" }
    private fun libName() = when (os) { "darwin" -> "libpg_query.dylib"; "win32" -> "pg_query.dll"; else -> "libpg_query.so" }

    /** Part of the cache path: a changed library version can never be shadowed by a stale unpacked copy. Bump when the bundled libraries change. */
    private const val CACHE_KEY = "jna-5.18.1_libpg_query-16-5.2.0_17-6.2.5"

    private val root: File by lazy { usableCacheDir() }

    fun cacheDir(): File {
        val base = System.getProperty("lethe.native.dir") ?: (System.getProperty("user.home") + "/.cache/lethe/natives")
        return File(File(base, CACHE_KEY), Platform.RESOURCE_PREFIX)
    }

    /** The unpacked parser library of PostgreSQL [major] (bundled at `pg<major>/<platform>/`, built by tools/build-native.sh), or null when this build has none for the platform. */
    fun parserLibrary(major: Int): File? {
        prepare()
        val dir = File(root, "pg$major").also { it.mkdirs(); ownerOnly(it) }
        val file = File(dir, libName())
        return if (runCatching { unpack("/pg$major/${Platform.RESOURCE_PREFIX}/${libName()}", file) }.getOrDefault(false)) file else null
    }

    /**
     * Writes the bundled [resource] to [target] unless [target] already holds exactly the same bytes (compared by SHA-256, not by size, so a tampered or
     * stale file in the cache is replaced). The file and its directory are made owner-only where the file system supports POSIX permissions, because
     * native code is loaded from here.
     */
    private fun unpack(resource: String, target: File): Boolean {
        val stream = NativeLibraries::class.java.getResourceAsStream(resource) ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resource) ?: return false
        stream.use { input ->
            val bytes = input.readBytes()
            if (target.isFile && sha256(target.readBytes()).contentEquals(sha256(bytes))) return true
            val tmp = File.createTempFile(target.name, ".tmp", target.parentFile)
            tmp.writeBytes(bytes)
            ownerOnly(tmp)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        return true
    }

    /** A copy of [file] in a fresh private temporary directory, for when the cache directory is mounted without execute permission and the library cannot be loaded from it. */
    fun privateCopy(file: File): File {
        val dir = Files.createTempDirectory("lethe-native-").toFile().also { ownerOnly(it); it.deleteOnExit() }
        return File(dir, file.name).also { Files.copy(file.toPath(), it.toPath()); ownerOnly(it); it.deleteOnExit() }
    }

    private fun sha256(b: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(b)

    private fun ownerOnly(f: File) {
        runCatching { Files.setPosixFilePermissions(f.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString(if (f.isDirectory) "rwx------" else "rwx------")) }
    }

    /** The cache directory, or a private temporary directory when the cache cannot be created or written (read-only home, containers). */
    private fun usableCacheDir(): File {
        val dir = cacheDir()
        val ok = runCatching { dir.mkdirs(); ownerOnly(dir); dir.isDirectory && dir.canWrite() }.getOrDefault(false)
        if (ok) return dir
        return Files.createTempDirectory("lethe-native-").toFile().also { ownerOnly(it); it.deleteOnExit() }
    }

    fun prepare() {
        if (prepared) return
        synchronized(this) {
            if (prepared) return
            runCatching {
                val dir = root
                // jnidispatch ships inside the JNA jar under com/sun/jna/<platform>/
                if (System.getProperty("jna.boot.library.path") == null && unpack("/com/sun/jna/${Platform.RESOURCE_PREFIX}/${dispatchName()}", File(dir, dispatchName())))
                    System.setProperty("jna.boot.library.path", dir.absolutePath)
            }
            prepared = true
        }
    }
}
