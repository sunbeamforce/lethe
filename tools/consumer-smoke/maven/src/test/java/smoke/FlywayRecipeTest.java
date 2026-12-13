// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The Flyway recipe of the documentation (docs/guides/recipes.md): migrate once, every test starts from the migrated state. */
@LetheTest
class FlywayRecipeTest {
    @BeforeAll
    static void migrate(Lethe lethe) {
        Flyway.configure().dataSource(lethe.jdbcUrl(), lethe.username(), lethe.password()).load().migrate();
    }

    @Test
    void seesTheMigratedSchemaAndRestoresAfterEachTest(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            s.execute("insert into orders (customer, total) values ('a', 5.00)");
            try (ResultSet r = s.executeQuery("select count(*) from orders")) {
                r.next();
                assertEquals(2, r.getInt(1));
            }
        }
    }

    @Test
    void startsFromTheMigratedStateAgain(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("select count(*) from orders")) {
            r.next();
            assertEquals(1, r.getInt(1));
        }
    }
}
