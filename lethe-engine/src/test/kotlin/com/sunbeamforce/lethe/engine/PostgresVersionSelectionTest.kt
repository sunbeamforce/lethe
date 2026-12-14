// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** ADR 0025: the property wins, then a profile artifact, then 19; two different profile artifacts are an error that names both. */
class PostgresVersionSelectionTest {
    private val pg17 = "jar:file:/m2/lethe-profile-pg17.jar!/META-INF/lethe/postgres-version" to "17"
    private val pg18 = "jar:file:/m2/lethe-profile-pg18.jar!/META-INF/lethe/postgres-version" to "18"

    @Test fun theDefaultIsNineteen() = assertEquals(19, PostgresVersion.choose(null, emptyList()).major)
    @Test fun aProfileArtifactSelectsItsMajor() = assertEquals(17, PostgresVersion.choose(null, listOf(pg17)).major)
    @Test fun theSamePropertyOrProfileTwiceIsFine() = assertEquals(17, PostgresVersion.choose(null, listOf(pg17, pg17)).major)
    @Test fun thePropertyBeatsTheProfile() = assertEquals(16, PostgresVersion.choose("16", listOf(pg17)).major)
    @Test fun aBareMajorMeansThePinnedMinor() = assertEquals("18.7", PostgresVersion.choose("18", emptyList()).text)

    @Test fun twoDifferentProfilesAreAnErrorNamingBoth() {
        val e = assertThrows(IllegalStateException::class.java) { PostgresVersion.choose(null, listOf(pg17, pg18)) }
        assertTrue(e.message!!.contains("lethe-profile-pg17") && e.message!!.contains("lethe-profile-pg18"), e.message)
    }

    @Test fun anUnknownMajorIsRefused() { assertThrows(IllegalArgumentException::class.java) { PostgresVersion.choose("15", emptyList()) } }

    @Test fun profilesWithoutOwnParserUseTheNewestGrammarThereIs() {
        assertEquals(listOf(16, 17, 17, 17), PostgresVersion.supported.map { it.parserMajor })
    }
}
