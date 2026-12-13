// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package demo;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.testcontainers.containers.PostgreSQLContainer;

/** Only active with -Dspring.profiles.active=real: the same tests then run against a real PostgreSQL in Docker. */
@TestConfiguration(proxyBeanMethods = false)
@Profile("real")
class RealPostgres {
  @Bean @ServiceConnection PostgreSQLContainer<?> postgres() { return new PostgreSQLContainer<>("postgres:16"); }
}
