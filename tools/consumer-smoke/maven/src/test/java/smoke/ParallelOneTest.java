// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Two test classes with a table of the same name: they run at the same time (the latch opens only when both are inside), each in its own database. */
@LetheTest
class ParallelOneTest {
    @Test
    void ownDatabaseWhileTheOtherClassRuns(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            s.execute("create table same_name (id int primary key)");
            for (int i = 0; i < 100; i++) {
                s.execute("insert into same_name values (" + i + ")");
            }
            ParallelLatch.BOTH_INSIDE.countDown();
            assertTrue(ParallelLatch.BOTH_INSIDE.await(30, TimeUnit.SECONDS), "the two test classes did not run at the same time");
            try (ResultSet r = s.executeQuery("select count(*) from same_name")) {
                r.next();
                assertEquals(100, r.getInt(1));
            }
        }
    }
}
