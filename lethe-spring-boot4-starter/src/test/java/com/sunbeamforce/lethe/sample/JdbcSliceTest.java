// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.jdbc.core.JdbcTemplate;

@JdbcTest
class JdbcSliceTest {
    @Autowired JdbcTemplate jdbc;

    @Test void readsWhatFlywayCreated() {
        assertThat(jdbc.queryForObject("select count(*) from book", Integer.class)).isEqualTo(1);
        List<Map<String, Object>> rows = jdbc.queryForList("select title, price from book");
        assertThat(rows.get(0)).containsEntry("title", "Seed Book");
    }

    @Test void catalogQueriesWork() {
        assertThat(jdbc.queryForList("select indexname from pg_indexes where tablename = 'book' order by indexname", String.class))
            .contains("book_published", "book_title_lower");
        assertThat(jdbc.queryForObject("select column_name from information_schema.columns where table_name = 'book' and ordinal_position = 2", String.class)).isEqualTo("title");
    }

    @Test void batchesAndGeneratedKeys() {
        int[] counts = jdbc.batchUpdate("insert into book (title, isbn) values (?, ?)", List.of(new Object[] {"A", "I-A"}, new Object[] {"B", "I-B"}));
        assertThat(counts).containsExactly(1, 1);
        assertThat(jdbc.queryForObject("select count(*) from book", Integer.class)).isEqualTo(3);
    }
}
