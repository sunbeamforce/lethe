// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.spring.boot;

import com.sunbeamforce.lethe.server.EmbeddedLethe;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Starts a Lethe server with the application context and makes it the application's database: the {@code DataSource} (and so Flyway, Liquibase and JPA) connect to it.
 * Meant for tests: put the starter on the test classpath only. {@code lethe.enabled=false} switches it off; {@code lethe.database} names the database (default {@code lethe}).
 */
@AutoConfiguration(before = DataSourceAutoConfiguration.class)
@ConditionalOnClass({JdbcConnectionDetails.class, EmbeddedLethe.class})
@ConditionalOnProperty(prefix = "lethe", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LetheAutoConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public EmbeddedLethe embeddedLethe(Environment env) {
        return new EmbeddedLethe(env.getProperty("lethe.database", "lethe"));
    }

    @Bean
    @ConditionalOnMissingBean(JdbcConnectionDetails.class)
    public JdbcConnectionDetails letheJdbcConnectionDetails(EmbeddedLethe lethe) {
        return new JdbcConnectionDetails() {
            @Override public String getJdbcUrl() { return lethe.getJdbcUrl(); }
            @Override public String getUsername() { return lethe.getUsername(); }
            @Override public String getPassword() { return lethe.getPassword(); }
        };
    }
}
