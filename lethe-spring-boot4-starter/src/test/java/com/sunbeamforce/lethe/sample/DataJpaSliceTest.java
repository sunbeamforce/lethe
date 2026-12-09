// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;

/** The usual JPA slice: Flyway builds the schema, Hibernate validates it, every test rolls back. No test configuration is needed beyond the starter on the classpath. */
@DataJpaTest
class DataJpaSliceTest {
    @Autowired BookRepository books;

    @Test void seededByFlyway() {
        assertThat(books.findAll()).extracting(Book::getTitle).containsExactly("Seed Book");
    }

    @Test void savesAndQueries() {
        books.save(new Book("Dune", "ISBN-1", new BigDecimal("12.50"), LocalDate.of(1965, 8, 1)));
        books.save(new Book("Emma", "ISBN-2", new BigDecimal("5.00"), LocalDate.of(1815, 12, 23)));
        books.flush();
        assertThat(books.findByPublishedAfterOrderByTitle(LocalDate.of(1900, 1, 1))).extracting(Book::getTitle).containsExactly("Dune", "Seed Book");
        assertThat(books.search("UN")).extracting(Book::getIsbn).containsExactly("ISBN-1");
        assertThat(books.countPricierThan(new BigDecimal("9"))).isEqualTo(2);
    }

    @Test void uniqueConstraintsHold() {
        books.saveAndFlush(new Book("Unique", "ISBN-9", BigDecimal.ONE, null));
        assertThatThrownBy(() -> books.saveAndFlush(new Book("Other", "ISBN-9", BigDecimal.ONE, null))).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void expressionIndexesHold() {
        assertThatThrownBy(() -> books.saveAndFlush(new Book("seed book", "ISBN-8", BigDecimal.ONE, null))).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void rollsBackBetweenTests() {
        assertThat(books.count()).isEqualTo(1);
        books.save(new Book("Leftover", "ISBN-7", BigDecimal.ONE, null));
        books.flush();
    }
}
