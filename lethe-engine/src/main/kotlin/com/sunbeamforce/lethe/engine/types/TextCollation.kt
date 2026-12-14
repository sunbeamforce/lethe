// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.text.Collator
import java.util.Locale

/**
 * How text is ordered (ADR 0023). The database default is an approximation of PostgreSQL's `en_US.UTF-8` built on the JDK collator (tertiary strength, canonical
 * decomposition); `-Dlethe.collation=C` selects byte order for the whole JVM, and `COLLATE "C"` selects it for one column or expression. Equality is always bytewise
 * (a deterministic collation: strings that the collator ranks equal are ordered by code point, so they never compare equal).
 */
internal object TextCollation {
    private val bytewise = setOf("C", "POSIX", "ucs_basic")

    /** `-Dlethe.collation`, read once: it is a setting of the JVM, like `lethe.postgres.version`. */
    private val configured: String = System.getProperty("lethe.collation")?.takeIf { it.isNotBlank() } ?: "en_US"
    @Volatile private var forced: String? = null
    @Volatile private var defaultBytewise: Boolean = configured in bytewise

    /** The default collation's name: `en_US`, or `C` when started with `-Dlethe.collation=C`. */
    val defaultName: String get() = forced ?: configured

    /** For tests of both settings in one JVM: replaces the configured default until called again with null. */
    fun overrideForTests(name: String?) { forced = name; defaultBytewise = defaultName in bytewise }

    /** True when [collation] (null or `default` meaning the database default) orders text by code point. */
    fun isBytewise(collation: String?): Boolean = if (collation == null || collation == "default") defaultBytewise else collation in bytewise

    private val collator = ThreadLocal.withInitial {
        Collator.getInstance(Locale.US).apply { strength = Collator.TERTIARY; decomposition = Collator.CANONICAL_DECOMPOSITION }
    }

    fun compare(a: String, b: String, collation: String? = null): Int {
        if (a == b) return 0
        if (isBytewise(collation)) return TypeSupport.compareCodePoints(a, b)
        val c = collator.get().compare(a, b)
        return if (c != 0) c else TypeSupport.compareCodePoints(a, b)
    }
}
