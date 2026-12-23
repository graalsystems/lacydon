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
import java.util.Map;

/**
 * F9.8 (ADR 0053): the OTLP export of graal-api traces is ARMED if, and only if, a collector
 * is configured ({@code graal.otel.exporter.endpoint} ← {@code GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT}).
 *
 * <h2>Why a post-processor and not three lines of {@code application.yml}</h2>
 * <p>Spring Boot creates the OTLP exporter as soon as {@code
 * management.opentelemetry.tracing.export.otlp.endpoint} EXISTS — an empty {@code ${GRAAL_…:}} counts as present
 * (an empty value is not "no value", rule 7 of {@code backend/CLAUDE.md}). The exporter would then target an
 * empty URL and log an error for every batch of spans. Here, Boot's property is only set if the address is not
 * empty; otherwise {@code management.tracing.export.enabled=false}: the traces exist (identifiers
 * in the logs, W3C propagation to outbound calls and runs), nothing goes out on the network.
 * The OTLP export of LOGS and METRICS stays off: logs go to standard output
 * (Loki), metrics are read by VictoriaMetrics on {@code /actuator/prometheus}.</p>
 *
 * <p>The address is the OTLP/HTTP root of the collector; {@code /v1/traces} is added if missing.</p>
 */
public class TelemetryEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String ENDPOINT = "graal.otel.exporter.endpoint";
    static final String HEADERS = "graal.otel.exporter.headers";
    static final String SOURCE = "graal-telemetry";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addFirst(new MapPropertySource(SOURCE, properties(
                environment.getProperty(ENDPOINT, ""), environment.getProperty(HEADERS, ""))));
    }

    static Map<String, Object> properties(String endpoint, String headers) {
        Map<String, Object> properties = new HashMap<>();
        // Logs never go out over OTLP: standard output is the source (Loki).
        properties.put("management.logging.export.otlp.enabled", "false");
        // Nor do METRICS: VictoriaMetrics reads them on /actuator/prometheus (the chart's VMPodScrape).
        // Without this line, micrometer-registry-otlp pushed every minute to localhost:4318 and
        // logged a WARN "Failed to publish metrics to OTLP receiver" (dev, 2026-10-15).
        properties.put("management.otlp.metrics.export.enabled", "false");
        String root = endpoint == null ? "" : endpoint.trim();
        if (root.isEmpty()) {
            properties.put("management.tracing.export.enabled", "false");
            return properties;
        }
        String traces = root.endsWith("/v1/traces") ? root : root.replaceAll("/+$", "") + "/v1/traces";
        properties.put("management.tracing.export.enabled", "true");
        properties.put("management.opentelemetry.tracing.export.otlp.endpoint", traces);
        // `key=value,key=value` (OTEL_EXPORTER_OTLP_HEADERS convention): a collector token comes from the vault.
        if (headers != null && !headers.isBlank()) {
            for (String pair : headers.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    properties.put("management.opentelemetry.tracing.export.otlp.headers." + pair.substring(0, eq).trim(),
                            pair.substring(eq + 1).trim());
                }
            }
        }
        return properties;
    }

    /** After the configuration files are loaded (ConfigDataEnvironmentPostProcessor). */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
