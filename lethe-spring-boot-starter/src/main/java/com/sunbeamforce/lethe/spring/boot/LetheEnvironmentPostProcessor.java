// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.spring.boot;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/** Test slices such as {@code @DataJpaTest} swap the DataSource for an embedded one unless told otherwise; with Lethe on the classpath they keep the Lethe one. Any explicit setting wins. */
public class LetheEnvironmentPostProcessor implements EnvironmentPostProcessor {
    @Override public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!"true".equals(environment.getProperty("lethe.enabled", "true"))) return;
        environment.getPropertySources().addLast(new MapPropertySource("lethe-defaults", Map.of("spring.test.database.replace", "none")));
    }
}
