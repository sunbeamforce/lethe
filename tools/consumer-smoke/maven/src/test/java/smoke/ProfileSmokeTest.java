// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package smoke;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** Runs when the consumer is built with `-Dlethe.profile=NN`: the project then depends on `lethe-profile-pgNN`, and Lethe must behave as that major. */
@LetheTest
class ProfileSmokeTest {
    @Test
    void theProfileArtifactSelectsItsMajor(Lethe lethe) throws Exception {
        String expected = System.getProperty("expected.major");
        assumeTrue(expected != null && !expected.isEmpty() && !expected.startsWith("${"));
        try (Connection c = lethe.connection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("show server_version")) {
            r.next();
            assertEquals(expected, r.getString(1).split("\\.")[0]);
        }
    }
}
