// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import com.sunbeamforce.lethe.junit.Lethe;
import com.sunbeamforce.lethe.junit.LetheTest;
import java.sql.*;
import org.junit.jupiter.api.Test;
@LetheTest
class LethePlainTest {
  @Test void sameTestOnLethe(Lethe lethe) throws Exception {
    try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
      s.execute("create table t (id int primary key)"); s.execute("insert into t values (1)");
      try (ResultSet r = s.executeQuery("select count(*) from t")) { r.next(); assertEquals(1, r.getInt(1)); }
    }
  }
}
