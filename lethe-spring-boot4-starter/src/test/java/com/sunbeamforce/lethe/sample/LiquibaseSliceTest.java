// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {
    "spring.flyway.enabled=false",
    "spring.liquibase.enabled=true",
    "spring.jpa.hibernate.ddl-auto=none",
    "spring.liquibase.change-log=classpath:db/changelog/changelog.xml"
})
class LiquibaseSliceTest {
    @Autowired JdbcTemplate jdbc;

    @Test void liquibaseBuiltTheSchema() {
        assertThat(jdbc.queryForObject("select name from author", String.class)).isEqualTo("Seed Author");
        assertThat(jdbc.queryForObject("select count(*) from databasechangelog", Integer.class)).isEqualTo(1);
    }
}
