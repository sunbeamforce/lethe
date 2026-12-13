// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
@DataJpaTest
@Import(RealPostgres.class)
class OrderRepositoryTest {
  @Autowired OrderRepository repo;
  @Test void seesTheMigratedSeedRow() { assertEquals(1, repo.findByCustomerOrderByIdDesc("seed").size()); }
  @Test void saves() { repo.save(new Orders("ann", new BigDecimal("5.00"))); assertEquals(2, repo.count()); }
}
