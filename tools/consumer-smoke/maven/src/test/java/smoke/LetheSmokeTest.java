// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

@LetheTest
class LetheSmokeTest {
    @Test
    void parsesAndRunsPostgresSql(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            s.execute("create table t (id serial primary key, v jsonb not null, ts timestamptz default now())");
            s.execute("insert into t (v) values ('{\"a\": [1,2,3]}') on conflict do nothing");
            try (ResultSet r = s.executeQuery("select v -> 'a' ->> 1 as second, version() like 'PostgreSQL 19%' as pg from t")) {
                r.next();
                assertEquals("2", r.getString("second"));
                assertEquals(true, r.getBoolean("pg"));
            }
        }
    }
}
