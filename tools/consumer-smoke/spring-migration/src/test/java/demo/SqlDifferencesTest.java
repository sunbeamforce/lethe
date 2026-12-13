// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The table "What changes when you leave H2" of docs/guides/migrating.md: the same statements on H2 2.3 in PostgreSQL mode (the version Spring Boot 3.5 manages)
 * and on Lethe, with the outcome each is expected to have. A change on either side fails this test, so the documentation cannot drift.
 */
@LetheTest
class SqlDifferencesTest {
    record Case(String label, String setup, String sql, String h2, String lethe) {}

    static String run(Connection c, Case k) {
        try (Statement s = c.createStatement()) {
            if (!k.setup.isEmpty()) {
                s.execute(k.setup);
            }
            if (s.execute(k.sql)) {
                try (ResultSet r = s.getResultSet()) {
                    r.next();
                    return "ok, value " + r.getString(1);
                }
            }
            return "ok";
        } catch (SQLException e) {
            return "error " + e.getSQLState();
        }
    }

    @Test
    void sameStatementsOnH2AndLethe(Lethe lethe) throws Exception {
        List<Case> cases = List.of(
            new Case("auto_increment column", "", "create table a1 (id int auto_increment primary key)", "error 42001", "error 42601"),
            new Case("TOP n", "", "select top 1 1", "error 42000", "error 42601"),
            new Case("CREATE ALIAS", "", "create alias hello1 for \"java.lang.System.currentTimeMillis\"", "ok", "error 42601"),
            new Case("MERGE ... KEY (...)", "create table a4 (id int primary key)", "merge into a4 key(id) values (1)", "ok", "error 42601"),
            new Case("type tinyint", "", "create table a5 (c tinyint)", "error HY004", "error 42704"),
            new Case("type datetime", "", "create table a6 (c datetime)", "ok", "error 42704"),
            new Case("type double", "", "create table a7 (c double)", "ok", "error 42704"),
            new Case("type clob", "", "create table a8 (c clob)", "ok", "error 42704"),
            new Case("type blob", "", "create table a9 (c blob)", "error HY004", "error 42704"),
            new Case("partial index", "create table a10 (c int)", "create index a10i on a10 (c) where c is not null", "error 42000", "ok"),
            new Case("boolean = 1", "create table a12 (b boolean)", "select count(*) from a12 where b = 1", "error 90110", "error 42883"),
            new Case("table Mixed15 found as mixed15", "create table Mixed15 (x int)",
                "select count(*) from information_schema.tables where table_name = 'mixed15'", "ok, value 0", "ok, value 1"),
            new Case("table Mixed15 found as MIXED15", "",
                "select count(*) from information_schema.tables where table_name = 'MIXED15'", "ok, value 1", "ok, value 0"));
        try (Connection h2 = DriverManager.getConnection("jdbc:h2:mem:cmp;MODE=PostgreSQL"); Connection lt = lethe.connection()) {
            for (Case k : cases) {
                String onH2 = run(h2, k);
                String onLethe = run(lt, k);
                assertTrue(onH2.equals(k.h2) && onLethe.equals(k.lethe), k.label + ": H2 " + onH2 + " (expected " + k.h2 + "), Lethe " + onLethe + " (expected " + k.lethe + ")");
            }
        }
    }
}
