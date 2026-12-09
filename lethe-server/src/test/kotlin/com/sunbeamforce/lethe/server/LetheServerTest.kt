// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException

class LetheServerTest {
    private fun connect(s: LetheServer) = DriverManager.getConnection(s.jdbcUrl, "u", "p")

    @Test fun pgjdbcCrud() {
        LetheServer().use { server ->
            connect(server).use { c ->
                c.createStatement().use { it.execute("create table t (id bigserial primary key, name varchar(20) not null, n numeric(10,2), ts timestamptz)") }
                c.prepareStatement("insert into t (name, n) values (?, ?)", java.sql.Statement.RETURN_GENERATED_KEYS).use { ps ->
                    ps.setString(1, "alice"); ps.setBigDecimal(2, java.math.BigDecimal("12.345")); assertEquals(1, ps.executeUpdate())
                    ps.generatedKeys.use { rs -> rs.next(); assertEquals(1L, rs.getLong(1)) }
                }
                c.prepareStatement("select id, name, n from t where id = ?").use { ps ->
                    ps.setLong(1, 1); ps.executeQuery().use { rs -> rs.next(); assertEquals("alice", rs.getString("name")); assertEquals(java.math.BigDecimal("12.35"), rs.getBigDecimal("n")) }
                }
                c.prepareStatement("update t set name = ? where id = ?").use { ps -> ps.setString(1, "bob"); ps.setLong(2, 1); assertEquals(1, ps.executeUpdate()) }
                c.createStatement().use { st -> st.executeQuery("select name from t").use { rs -> rs.next(); assertEquals("bob", rs.getString(1)) } }
                val e = assertThrows(SQLException::class.java) { c.createStatement().use { it.execute("insert into t (id, name) values (1, 'dup')") } }
                assertEquals("23505", e.sqlState)
            }
        }
    }

    @Test fun twoConnectionsDoNotBlockEachOther() {
        LetheServer().use { server ->
            connect(server).use { a -> connect(server).use { b ->
                a.createStatement().use { it.execute("create table t (id int primary key)") }
                a.autoCommit = false
                a.createStatement().use { it.execute("insert into t values (1)") }
                b.createStatement().use { it.execute("insert into t values (2)") }          // would hang under a global writer lock
                a.commit()
                b.createStatement().use { st -> st.executeQuery("select id from t order by id").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)); rs.next(); assertEquals(2, rs.getInt(1)) } }
            } }
        }
    }

    @Test fun jdbcSavepointsRecoverFromErrors() {
        LetheServer().use { server ->
            connect(server).use { c ->
                c.createStatement().use { it.execute("create table t (id int primary key)") }
                c.autoCommit = false
                c.createStatement().use { it.execute("insert into t values (1)") }
                val sp = c.setSavepoint()
                try { c.createStatement().use { it.execute("insert into t values (1)") } } catch (e: SQLException) { assertEquals("23505", e.sqlState); c.rollback(sp) }
                c.createStatement().use { it.execute("insert into t values (2)") }
                c.commit()
                c.createStatement().use { st -> st.executeQuery("select id from t order by id").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)); rs.next(); assertEquals(2, rs.getInt(1)) } }
            }
        }
    }

    @Test fun queryTimeoutAndCancelGoThroughTheCancelRequest() {
        LetheServer().use { server ->
            connect(server).use { c ->
                c.createStatement().use { st ->
                    st.queryTimeout = 1
                    val start = System.nanoTime()
                    val e = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException::class.java) { st.execute("select pg_sleep(30)") }
                    assertEquals("57014", e.sqlState)
                    assertTrue((System.nanoTime() - start) / 1_000_000 < 5000, "the timeout cut the statement short")
                    st.queryTimeout = 0
                    st.executeQuery("select 1").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }       // the connection is usable afterwards
                }
                // cancel from another thread
                c.createStatement().use { st ->
                    val t = Thread { Thread.sleep(300); st.cancel() }.also { it.start() }
                    val e = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException::class.java) { st.execute("select pg_sleep(30)") }
                    assertEquals("57014", e.sqlState)
                    t.join()
                }
            }
        }
    }

    @Test fun terminateBackendClosesTheConnection() {
        LetheServer().use { server ->
            connect(server).use { victim ->
                val pid = victim.createStatement().use { st -> st.executeQuery("select pg_backend_pid()").use { it.next(); it.getInt(1) } }
                connect(server).use { admin ->
                    admin.createStatement().use { st -> st.executeQuery("select pg_terminate_backend($pid)").use { it.next(); assertTrue(it.getBoolean(1)) } }
                }
                Thread.sleep(200)
                org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException::class.java) { victim.createStatement().use { st -> st.executeQuery("select 1") } }
            }
        }
    }

    @Test fun pgjdbcNetworkTypes() {
        LetheServer().use { server ->
            DriverManager.getConnection(server.jdbcUrl + (if (server.jdbcUrl.contains("?")) "&" else "?") + "prepareThreshold=1&binaryTransfer=true", "u", "p").use { c ->
                c.createStatement().use { it.execute("create table n (id int primary key, ip inet, net cidr, mac macaddr)") }
                c.prepareStatement("insert into n values (?, ?, ?, ?)").use { ps ->
                    for (i in 1..3) {   // the third round runs as a server-side prepared statement, binary
                        ps.setInt(1, i)
                        ps.setObject(2, org.postgresql.util.PGobject().also { it.type = "inet"; it.value = "10.0.0.$i/24" })
                        ps.setObject(3, org.postgresql.util.PGobject().also { it.type = "cidr"; it.value = "10.0.$i.0/24" })
                        ps.setObject(4, org.postgresql.util.PGobject().also { it.type = "macaddr"; it.value = "08:00:2b:01:02:0$i" })
                        assertEquals(1, ps.executeUpdate())
                    }
                }
                c.prepareStatement("select ip, net, mac, ip << ? from n where id = ?").use { ps ->
                    ps.setObject(1, org.postgresql.util.PGobject().also { it.type = "inet"; it.value = "10.0.0.0/8" }); ps.setInt(2, 3)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        assertEquals("10.0.0.3/24", rs.getString(1)); assertEquals("10.0.3.0/24", rs.getString(2)); assertEquals("08:00:2b:01:02:03", rs.getString(3)); assertTrue(rs.getBoolean(4))
                        assertEquals("inet", (rs.getObject(1) as org.postgresql.util.PGobject).type)
                    }
                }
            }
        }
    }

    @Test fun pgjdbcRangeTypes() {
        LetheServer().use { server ->
            DriverManager.getConnection(server.jdbcUrl + (if (server.jdbcUrl.contains("?")) "&" else "?") + "prepareThreshold=1&binaryTransfer=true", "u", "p").use { c ->
                c.createStatement().use { it.execute("create table r (id int primary key, i int4range, d daterange, t tstzrange)") }
                c.prepareStatement("insert into r values (?, ?, ?, ?)").use { ps ->
                    for (i in 1..3) {   // the third round runs server-side prepared, binary
                        ps.setInt(1, i)
                        ps.setObject(2, org.postgresql.util.PGobject().also { it.type = "int4range"; it.value = "[$i,10]" })
                        ps.setObject(3, org.postgresql.util.PGobject().also { it.type = "daterange"; it.value = "[2026-01-0$i,2026-02-01)" })
                        ps.setObject(4, org.postgresql.util.PGobject().also { it.type = "tstzrange"; it.value = "[2026-01-01 00:00:00+00,2026-01-0${i + 1} 00:00:00+00)" })
                        assertEquals(1, ps.executeUpdate())
                    }
                }
                c.prepareStatement("select i, d, t, lower(i), upper(d) from r where id = ?").use { ps ->
                    ps.setInt(1, 3)
                    ps.executeQuery().use { rs ->
                        assertTrue(rs.next())
                        assertEquals("[3,11)", rs.getString(1)); assertEquals("[2026-01-03,2026-02-01)", rs.getString(2)); assertTrue(rs.getString(3).matches(Regex("""\["2026-0?1-0[12] \d\d:00:00[+-]\d\d","2026-01-0[34] \d\d:00:00[+-]\d\d"\)""")), rs.getString(3)); assertEquals(3, rs.getInt(4))
                        assertEquals("2026-02-01", rs.getString(5)); assertEquals("int4range", (rs.getObject(1) as org.postgresql.util.PGobject).type)
                    }
                }
            }
        }
    }

    @Test fun exclusionConstraintStaysFastForTenThousandRows() {
        LetheServer().use { server ->
            connect(server).use { c ->
                c.createStatement().use { st ->
                    st.execute("create extension btree_gist")
                    st.execute("create table b (id int, room int, during int4range, exclude using gist (room with =, during with &&))")
                    val start = System.nanoTime()
                    st.execute("insert into b select g, g % 100, int4range(g * 10, g * 10 + 5) from generate_series(1, 10000) g")
                    val ms = (System.nanoTime() - start) / 1_000_000
                    assertTrue(ms < 5_000, "10,000 inserts took $ms ms")
                    val e = assertThrows(SQLException::class.java) { st.execute("insert into b values (0, 1, int4range(10, 12))") }
                    assertEquals("23P01", e.sqlState)
                }
            }
        }
    }

    @Test fun rolesLogInWithTheirOwnRightsAndPasswordsAreCheckedWhenAsked() {
        LetheServer().use { server ->
            DriverManager.getConnection(server.jdbcUrl, "postgres", "x").use { admin ->
                admin.createStatement().use { st ->
                    st.execute("create role app login password 'secret'"); st.execute("create role nologin1"); st.execute("create table t (id int)"); st.execute("insert into t values (1)")
                }
            }
            DriverManager.getConnection(server.jdbcUrl, "app", "anything").use { c ->          // trust is the default: the password is not asked for
                val e = assertThrows(SQLException::class.java) { c.createStatement().use { it.executeQuery("select * from t") } }
                assertEquals("42501", e.sqlState)
            }
            assertEquals("28000", assertThrows(SQLException::class.java) { DriverManager.getConnection(server.jdbcUrl, "nologin1", "x") }.sqlState)
            System.setProperty("lethe.auth", "password")
            try {
                assertEquals("28P01", assertThrows(SQLException::class.java) { DriverManager.getConnection(server.jdbcUrl, "app", "wrong") }.sqlState)
                DriverManager.getConnection(server.jdbcUrl, "app", "secret").use { c -> c.createStatement().use { it.executeQuery("select current_user").use { rs -> rs.next(); assertEquals("app", rs.getString(1)) } } }
            } finally { System.clearProperty("lethe.auth") }
        }
    }
}
