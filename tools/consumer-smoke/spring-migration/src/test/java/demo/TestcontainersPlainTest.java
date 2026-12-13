// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.sql.*;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
@Testcontainers
class TestcontainersPlainTest {
  @Container static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
  @Test void worksOnARealServer() throws Exception {
    try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()); Statement s = c.createStatement()) {
      s.execute("create table t (id int primary key)"); s.execute("insert into t values (1)");
      try (ResultSet r = s.executeQuery("select count(*) from t")) { r.next(); assertEquals(1, r.getInt(1)); }
    }
  }
}
