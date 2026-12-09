// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.math.BigDecimal;
import java.time.LocalDate;

@Entity
public class Book {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private String title;
    private String isbn;
    @Column(nullable = false)
    private BigDecimal price = BigDecimal.ZERO;
    private LocalDate published;

    protected Book() {}

    public Book(String title, String isbn, BigDecimal price, LocalDate published) {
        this.title = title; this.isbn = isbn; this.price = price; this.published = published;
    }

    public Long getId() { return id; }
    public String getTitle() { return title; }
    public String getIsbn() { return isbn; }
    public BigDecimal getPrice() { return price; }
    public LocalDate getPublished() { return published; }
}
