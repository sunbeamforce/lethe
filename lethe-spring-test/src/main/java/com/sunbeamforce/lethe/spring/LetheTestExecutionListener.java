// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.spring;

import com.sunbeamforce.lethe.server.EmbeddedLethe;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/**
 * After every test method the Lethe database goes back to the state it had when the first test of the Spring context started (the migrated state: Flyway,
 * Liquibase or {@code schema.sql} ran while the context started). It runs after the test-managed transaction has ended, and does nothing for a test that wrote nothing.
 * Turn it off with {@code lethe.reset-between-tests=false}.
 *
 * <p>Written in Java on purpose: Spring 7 needs kotlin-reflect for any Kotlin class it instantiates, and a Java project would not have it.
 */
public class LetheTestExecutionListener extends AbstractTestExecutionListener {
    /** afterTestMethod callbacks run in reverse order: below TransactionalTestExecutionListener (4000), so this one runs once the transaction was rolled back. */
    @Override public int getOrder() { return 3000; }

    private static EmbeddedLethe lethe(TestContext ctx) {
        if (!ctx.getApplicationContext().getEnvironment().getProperty("lethe.reset-between-tests", Boolean.class, true)) return null;
        return ctx.getApplicationContext().getBeanProvider(EmbeddedLethe.class).getIfAvailable();
    }

    @Override public void beforeTestMethod(TestContext testContext) {
        EmbeddedLethe lethe = lethe(testContext);
        if (lethe != null && !lethe.isMarked()) lethe.markMigrated();
    }

    @Override public void afterTestMethod(TestContext testContext) {
        EmbeddedLethe lethe = lethe(testContext);
        if (lethe != null) lethe.reset();
    }
}
