// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** The copy-a-database recipe of the documentation (docs/guides/using-lethe-in-tests.md). */
@LetheTest
class CloneRecipeTest {
    @Test
    void copyIsIndependentOfTheOriginal(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            s.execute("create table t (id int primary key, v text)");
            s.execute("insert into t values (1, 'a')");
            s.execute("create database copy1 template lethe");
        }
        String copyUrl = lethe.jdbcUrl().replaceAll("/lethe$", "/copy1");
        try (Connection c = DriverManager.getConnection(copyUrl, lethe.username(), lethe.password()); Statement s = c.createStatement()) {
            s.execute("insert into t values (2, 'b')");
            assertEquals(2, count(s));
        }
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            assertEquals(1, count(s));
        }
    }

    private static int count(Statement s) throws Exception {
        try (ResultSet r = s.executeQuery("select count(*) from t")) {
            r.next();
            return r.getInt(1);
        }
    }
}
