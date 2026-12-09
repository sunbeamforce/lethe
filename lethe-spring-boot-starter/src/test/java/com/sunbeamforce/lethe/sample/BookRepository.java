// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import java.time.LocalDate;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BookRepository extends JpaRepository<Book, Long> {
    List<Book> findByPublishedAfterOrderByTitle(LocalDate date);

    @Query("select b from Book b where lower(b.title) like lower(concat('%', :text, '%')) order by b.id")
    List<Book> search(@Param("text") String text);

    @Query(value = "select count(*) from book where price > :min", nativeQuery = true)
    long countPricierThan(@Param("min") java.math.BigDecimal min);
}
