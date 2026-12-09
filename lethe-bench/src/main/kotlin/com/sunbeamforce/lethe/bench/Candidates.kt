// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

/** All bake-off candidates. The real-Postgres oracle is `testcontainers-default`. */
object Candidates {
    fun all(): List<Candidate> = listOf(
        H2Candidate(),
        TestcontainersCandidate(tuned = false),
        TestcontainersCandidate(tuned = true),
        ZonkyCandidate(tuned = false),
        ZonkyCandidate(tuned = true),
        PgliteCandidate(),
    )

    /** Candidates plus Lethe itself (kept out of [all] so the bake-off baselines stay the same). */
    fun byId(id: String): Candidate = if (id == "lethe") LetheCandidate() else if (id == "zonky-c") ZonkyCandidate(tuned = false, cLocale = true) else all().first { it.id == id }
}
