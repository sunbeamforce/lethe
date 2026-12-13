// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

// The usual Testcontainers form (what tests looked like before Lethe). This project has the Lethe starter on the class path, so the starter is switched off here;
// in a project without it the property is not needed. Compiled by the consumer check, not run there (it needs Docker).
@DataJpaTest(properties = "lethe.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class ContainerBeforeTest {
  @Container @ServiceConnection static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
  @Autowired OrderRepository repo;
  @Test void seesTheMigratedSeedRow() { assertEquals(1, repo.findByCustomerOrderByIdDesc("seed").size()); }
}
