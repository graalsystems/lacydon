package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The FORMAT of graal-api logs: {@code graal.logging.format} ← {@code GRAAL_LOG_FORMAT}, translated into
 * Spring Boot's {@code logging.structured.format.console}; and, optionally, the root level
 * ({@code graal.logging.level} ← {@code GRAAL_LOG_LEVEL}).
 *
 * <ul>
 *   <li>{@code plain} (default): the usual text, the local loop does not change;</li>
 *   <li>{@code ecs}, {@code logstash}, {@code gelf}: one JSON line per event, with the MDC (traceId,
 *       spanId, and what {@link RequestContextWebFilter} sets: tenant, caller, route).</li>
 * </ul>
 *
 * <h2>Why a post-processor</h2>
 * <p>Like {@link TelemetryEnvironmentPostProcessor}: an empty value is not "no value" (rule 7
 * of {@code backend/CLAUDE.md}). {@code logging.structured.format.console: ${GRAAL_LOG_FORMAT:}} set in
 * YAML would give Boot an EMPTY format as soon as the variable exists without a value, and {@code plain} is not
 * a format that Boot knows. Here, empty or {@code plain} = Boot's property is not set at all;
 * an unknown value stops startup while naming it, rather than letting Boot fail on a message
 * that does not cite the variable.</p>
 *
 * <h2>Why it happens in time</h2>
 * <p>The format is read by the {@code LoggingApplicationListener} (order {@code HIGHEST_PRECEDENCE + 20}) on
 * the {@code ApplicationEnvironmentPreparedEvent}. Environment post-processors run on the same
 * event, in the {@code EnvironmentPostProcessorApplicationListener} ({@code HIGHEST_PRECEDENCE + 10}):
 * before it. Order checked with {@code javap} on spring-boot 4.1.1 on 2026-10-19; registered in
 * {@code META-INF/spring.factories}, like the telemetry post-processor.</p>
 */
public class LoggingEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String FORMAT = "graal.logging.format";
    static final String LEVEL = "graal.logging.level";
    static final String SOURCE = "graal-logging";

    static final String PLAIN = "plain";
    /** The structured formats that Spring Boot 4.1 can write (StructuredLogFormatterFactory). */
    static final List<String> STRUCTURED = List.of("ecs", "logstash", "gelf");
    static final List<String> LEVELS = List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> properties = properties(environment.getProperty(FORMAT, ""), environment.getProperty(LEVEL, ""));
        if (!properties.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(SOURCE, properties));
        }
    }

    static Map<String, Object> properties(String format, String level) {
        Map<String, Object> properties = new HashMap<>();
        String f = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
        if (!f.isEmpty() && !PLAIN.equals(f)) {
            if (!STRUCTURED.contains(f)) {
                throw new IllegalArgumentException("GRAAL_LOG_FORMAT=" + format.trim() + ": unknown log format (expected: "
                        + PLAIN + ", " + String.join(", ", STRUCTURED) + ")");
            }
            properties.put("logging.structured.format.console", f);
        }
        String l = level == null ? "" : level.trim().toUpperCase(Locale.ROOT);
        if (!l.isEmpty()) {
            if (!LEVELS.contains(l)) {
                throw new IllegalArgumentException("GRAAL_LOG_LEVEL=" + level.trim() + ": unknown level (expected: "
                        + String.join(", ", LEVELS) + ")");
            }
            properties.put("logging.level.root", l);
        }
        return properties;
    }

    /** After the configuration files are loaded (ConfigDataEnvironmentPostProcessor). */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
