// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.junit

import com.sunbeamforce.lethe.server.EmbeddedLethe
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.junit.jupiter.api.extension.ExtensionContext.Namespace
import java.sql.Connection
import java.sql.DriverManager

/**
 * Runs a Lethe server for the test class and puts its data back to the migrated state after every test.
 *
 * ```
 * @LetheTest
 * class OrderRepositoryTest {
 *     @BeforeAll static void migrate(Lethe lethe) { Flyway.configure().dataSource(lethe.jdbcUrl(), lethe.username(), lethe.password()).load().migrate(); }
 *     @Test void saves(Lethe lethe) throws Exception { try (Connection c = lethe.connection()) { ... } }
 * }
 * ```
 * The state at the start of the first test (after `@BeforeAll` ran the migrations) is what each later test starts from. Tests of one class must not run in parallel.
 */
public class LetheExtension : BeforeAllCallback, AfterAllCallback, BeforeEachCallback, AfterEachCallback, ParameterResolver {
    private val ns = Namespace.create(LetheExtension::class.java)

    private class Holder(val lethe: EmbeddedLethe) : ExtensionContext.Store.CloseableResource { override fun close() = lethe.close() }

    private fun holder(ctx: ExtensionContext): Holder = ctx.root.getStore(ns).getOrComputeIfAbsent(ctx.requiredTestClass.name, { Holder(EmbeddedLethe()) }, Holder::class.java)

    override fun beforeAll(context: ExtensionContext) { holder(context) }
    override fun afterAll(context: ExtensionContext) { context.root.getStore(ns).remove(context.requiredTestClass.name, Holder::class.java)?.close() }
    override fun beforeEach(context: ExtensionContext) { val l = holder(context).lethe; if (!l.isMarked) l.markMigrated() }
    override fun afterEach(context: ExtensionContext) { holder(context).lethe.reset() }

    override fun supportsParameter(p: ParameterContext, ctx: ExtensionContext): Boolean = p.parameter.type == Lethe::class.java || p.parameter.type == EmbeddedLethe::class.java
    override fun resolveParameter(p: ParameterContext, ctx: ExtensionContext): Any = holder(ctx).lethe.let { if (p.parameter.type == Lethe::class.java) Lethe(it) else it }
}

/** What a test sees of its database: where to connect and a ready connection. */
public class Lethe internal constructor(private val embedded: EmbeddedLethe) {
    public fun jdbcUrl(): String = embedded.jdbcUrl
    public fun username(): String = embedded.username
    public fun password(): String = embedded.password
    /** A new connection (the caller closes it); needs the PostgreSQL JDBC driver on the classpath. */
    public fun connection(): Connection = DriverManager.getConnection(embedded.jdbcUrl, embedded.username, embedded.password)
    /** Takes the current data as the state every test starts from; call it after changing the migrated state by hand. */
    public fun markMigrated(): Unit = embedded.markMigrated()
}
