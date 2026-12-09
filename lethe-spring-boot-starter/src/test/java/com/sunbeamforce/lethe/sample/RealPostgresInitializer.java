// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sample;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.util.Map;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * With {@code -Dsample.realpg=true} the samples run against a real PostgreSQL 16 instead of Lethe, to show the same assertions hold on both
 * (Lethe's reset-between-tests is not available there, so {@code ResetBetweenTestsTest} is skipped in that mode).
 */
public class RealPostgresInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static EmbeddedPostgres postgres;

    @Override public void initialize(ConfigurableApplicationContext ctx) {
        if (!Boolean.getBoolean("sample.realpg")) return;
        try {
            synchronized (RealPostgresInitializer.class) { if (postgres == null) postgres = EmbeddedPostgres.builder().start(); }
        } catch (IOException e) { throw new IllegalStateException(e); }
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("real-postgres", Map.of(
            "lethe.enabled", "false",
            "spring.datasource.url", postgres.getJdbcUrl("postgres", "postgres"),
            "spring.datasource.username", "postgres")));
    }
}
