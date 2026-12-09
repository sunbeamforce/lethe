// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Tests that commit (no test transaction): the starter puts the migrated state back after each one, through the same pooled connections. */
@SpringBootTest
@DisabledIfSystemProperty(named = "sample.realpg", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ResetBetweenTestsTest {
    @Autowired JdbcTemplate jdbc;

    @Test @Order(1) void firstTestCommitsRows() {
        jdbc.update("insert into book (title, isbn) values ('Committed', 'ISBN-C')");
        assertThat(jdbc.queryForObject("select count(*) from book", Integer.class)).isEqualTo(2);
    }

    @Test @Order(2) void secondTestStartsFromTheMigratedState() {
        assertThat(jdbc.queryForObject("select count(*) from book", Integer.class)).isEqualTo(1);
        jdbc.update("insert into book (title, isbn) values ('Committed', 'ISBN-C')");          // the unique keys are free again
    }

    @Test @Order(3) void identityStartsWhereTheMigrationLeftIt() {
        Long id = jdbc.queryForObject("insert into book (title) values ('Next') returning id", Long.class);
        assertThat(id).isEqualTo(2L);
    }
}
