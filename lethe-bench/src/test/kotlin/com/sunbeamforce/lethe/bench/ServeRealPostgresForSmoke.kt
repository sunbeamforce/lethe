// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.io.File
import java.sql.DriverManager

/** Serves a real Postgres 16 (zonky, C locale) on a fixed port until the stop file appears; used for the PetClinic smoke comparison: `-Dlethe.servepg=<port>`. */
@EnabledIfSystemProperty(named = "lethe.servepg", matches = "\\d+")
class ServeRealPostgresForSmoke {
    @Test fun serve() {
        val port = System.getProperty("lethe.servepg").toInt()
        val pg = EmbeddedPostgres.builder().setPort(port).setLocaleConfig("locale", "C").start()
        DriverManager.getConnection("jdbc:postgresql://localhost:$port/postgres", "postgres", "postgres").use { c -> c.createStatement().use { st ->
            st.execute("create role petclinic superuser login password 'petclinic'"); st.execute("create database petclinic owner petclinic") } }
        println("SERVING real Postgres on $port")
        val stop = File("/tmp/petclinic-smoke/stop-pg")
        while (!stop.exists()) Thread.sleep(500)
        pg.close()
    }
}
