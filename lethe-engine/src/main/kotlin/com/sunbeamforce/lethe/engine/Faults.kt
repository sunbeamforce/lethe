// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Failures to order on demand, for testing an application's retry and error handling: the next [times] statements whose text matches [pattern] (any statement
 * when null) fail with [sqlState] before doing anything. Set from code (`database.faults`) or from SQL (`select lethe_inject_fault('40001', 'update orders', 1)`).
 */
internal class Faults {
    private class Fault(val sqlState: String, val pattern: kotlin.text.Regex?, var remaining: Int)
    private val faults = CopyOnWriteArrayList<Fault>()

    fun inject(sqlState: String, pattern: String? = null, times: Int = 1) {
        require(SqlState.isValid(sqlState)) { "not a SQLSTATE: $sqlState" }
        require(times > 0) { "times must be positive" }
        faults += Fault(sqlState, pattern?.let { kotlin.text.Regex(it, RegexOption.IGNORE_CASE) }, times)
    }

    fun clear() { faults.clear() }

    /** Called before a statement runs: throws if a fault matches (and uses one of its repetitions). The fault-control functions themselves are exempt. */
    internal fun check(sql: String) {
        if (faults.isEmpty() || "lethe_inject_fault" in sql || "lethe_clear_faults" in sql) return
        for (f in faults) {
            if (f.pattern != null && !f.pattern.containsMatchIn(sql)) continue
            synchronized(f) { if (f.remaining <= 0) return@synchronized null else { f.remaining--; if (f.remaining == 0) faults.remove(f); f } } ?: continue
            throw PgException(f.sqlState, message(f.sqlState))
        }
    }

    private fun message(state: String) = when (state) {
        "40P01" -> "deadlock detected"
        "40001" -> "could not serialize access due to concurrent update"
        "55P03" -> "could not obtain lock on row in relation"
        "57014" -> "canceling statement due to statement timeout"
        "53300" -> "sorry, too many clients already"
        "08006" -> "connection failure"
        else -> "injected fault $state"
    }
}
