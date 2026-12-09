// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.time.OffsetDateTime

@Entity @Table(name = "owner")
open class Owner {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) open var id: Long? = null
    @Column(nullable = false, unique = true) open var email: String = ""
    @Column(nullable = false) open var name: String = ""
    @Version open var version: Long = 0
    @OneToMany(mappedBy = "owner", cascade = [CascadeType.ALL], orphanRemoval = true) open var pets: MutableList<Pet> = mutableListOf()
}

@Entity @Table(name = "pet")
@SequenceGenerator(name = "pet_seq", sequenceName = "pet_seq", allocationSize = 5)
open class Pet {
    @Id @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "pet_seq") open var id: Long? = null
    @Column(nullable = false) open var name: String = ""
    open var birthDate: java.time.LocalDate? = null
    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "owner_id") open var owner: Owner? = null
}

@Entity @Table(name = "doc")
open class Doc {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) open var id: Long? = null
    @JdbcTypeCode(SqlTypes.JSON) open var attrs: Map<String, Any?>? = null
}

@Entity @Table(name = "tagged")
open class Tagged {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) open var id: Long? = null
    @JdbcTypeCode(SqlTypes.ARRAY) open var tags: Array<String>? = null
}

@Entity @Table(name = "stamp")
open class Stamp {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) open var id: Long? = null
    open var at: Instant? = null
    open var offsetAt: OffsetDateTime? = null
}
