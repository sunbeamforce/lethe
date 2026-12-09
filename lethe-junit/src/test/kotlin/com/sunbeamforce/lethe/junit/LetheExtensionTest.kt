// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.junit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder

@LetheTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class LetheExtensionTest {
    @BeforeAll fun migrate(lethe: Lethe) {
        lethe.connection().use { c -> c.createStatement().use { s ->
            s.execute("create table item (id serial primary key, name text not null unique)")
            s.execute("insert into item (name) values ('seed')")
        } }
    }

    private fun names(lethe: Lethe): List<String> = lethe.connection().use { c -> c.createStatement().use { s -> s.executeQuery("select name from item order by id").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } } }

    @Test @Order(1) fun firstTestWritesAndSeesItsOwnRows(lethe: Lethe) {
        lethe.connection().use { it.createStatement().execute("insert into item (name) values ('first')") }
        assertEquals(listOf("seed", "first"), names(lethe))
    }

    @Test @Order(2) fun nextTestStartsFromTheMigratedState(lethe: Lethe) {
        assertEquals(listOf("seed"), names(lethe))
        lethe.connection().use { it.createStatement().execute("insert into item (name) values ('first')") }          // the same name works again: the unique index was restored too
        assertEquals(listOf("seed", "first"), names(lethe))
    }

    @Test @Order(3) fun sequencesRestartFromTheirMigratedPosition(lethe: Lethe) {
        val id = lethe.connection().use { c -> c.createStatement().use { s -> s.executeQuery("insert into item (name) values ('x') returning id").use { rs -> rs.next(); rs.getInt(1) } } }
        assertEquals(2, id)
    }
}
