package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.boot.support.EnvironmentPostProcessorApplicationListener;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** GRAAL_LOG_FORMAT / GRAAL_LOG_LEVEL → logging.structured.format.console / logging.level.root. */
class LoggingEnvironmentPostProcessorTest {

    @Test
    @DisplayName("plain, empty or blank: nothing is set — the local loop keeps the text (an empty value is not “no value”)")
    void plainOrEmptyLeavesBootAlone() {
        assertThat(LoggingEnvironmentPostProcessor.properties("plain", "")).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties("", null)).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties("  ", "  ")).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties(null, null)).isEmpty();
        assertThat(LoggingEnvironmentPostProcessor.properties(" PLAIN ", "")).isEmpty();
    }

    @Test
    @DisplayName("ecs, logstash, gelf (case and blanks ignored) → logging.structured.format.console")
    void structuredFormats() {
        assertThat(LoggingEnvironmentPostProcessor.properties("ecs", "")).containsExactly(Map.entry("logging.structured.format.console", "ecs"));
        assertThat(LoggingEnvironmentPostProcessor.properties(" Logstash ", "")).containsEntry("logging.structured.format.console", "logstash");
        assertThat(LoggingEnvironmentPostProcessor.properties("GELF", "")).containsEntry("logging.structured.format.console", "gelf");
    }

    @Test
    @DisplayName("optional root level; an unknown value stops startup, naming the variable")
    void levelAndUnknownValues() {
        assertThat(LoggingEnvironmentPostProcessor.properties("plain", "debug")).containsExactly(Map.entry("logging.level.root", "DEBUG"));
        assertThatThrownBy(() -> LoggingEnvironmentPostProcessor.properties("json", ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_LOG_FORMAT=json");
        assertThatThrownBy(() -> LoggingEnvironmentPostProcessor.properties("ecs", "bavard"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_LOG_LEVEL=bavard");
    }

    @Test
    @DisplayName("on an environment: the source goes before application.yml; empty = no source added")
    void postProcessesAnEnvironment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("application.yml",
                Map.of("graal.logging.format", "ecs", "graal.logging.level", "", "logging.level.root", "INFO")));
        new LoggingEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());
        assertThat(environment.getProperty("logging.structured.format.console")).isEqualTo("ecs");
        assertThat(environment.getProperty("logging.level.root")).isEqualTo("INFO");

        StandardEnvironment empty = new StandardEnvironment();
        empty.getPropertySources().addLast(new MapPropertySource("application.yml", Map.of("graal.logging.format", "")));
        new LoggingEnvironmentPostProcessor().postProcessEnvironment(empty, new SpringApplication());
        assertThat(empty.getPropertySources().contains(LoggingEnvironmentPostProcessor.SOURCE)).isFalse();
    }

    @Test
    @DisplayName("registered in spring.factories, and run BEFORE logging initialization")
    void registeredAndRunBeforeLoggingIsInitialized() throws Exception {
        // Names only: some Boot post-processors require constructor arguments.
        java.util.List<String> registered = new java.util.ArrayList<>();
        for (java.net.URL url : java.util.Collections.list(getClass().getClassLoader().getResources(SpringFactoriesLoader.FACTORIES_RESOURCE_LOCATION))) {
            java.util.Properties factories = new java.util.Properties();
            try (java.io.InputStream in = url.openStream()) {
                factories.load(in);
            }
            for (String name : factories.getProperty(EnvironmentPostProcessor.class.getName(), "").split(",")) {
                registered.add(name.trim());
            }
        }
        assertThat(registered).contains(LoggingEnvironmentPostProcessor.class.getName());
        // Both listen to ApplicationEnvironmentPreparedEvent: the lowest order goes first.
        assertThat(EnvironmentPostProcessorApplicationListener.DEFAULT_ORDER).isLessThan(LoggingApplicationListener.DEFAULT_ORDER);
    }
}
