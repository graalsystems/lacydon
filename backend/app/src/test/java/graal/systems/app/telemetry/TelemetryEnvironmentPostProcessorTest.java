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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** F9.8 (ADR 0053) : l'export OTLP n'est armé que si un collecteur est configuré. */
class TelemetryEnvironmentPostProcessorTest {

    @Test
    @DisplayName("sans collecteur : export coupé, aucune adresse posée")
    void noCollectorNoExport() {
        Map<String, Object> properties = TelemetryEnvironmentPostProcessor.properties("  ", "");
        assertThat(properties).containsEntry("management.tracing.export.enabled", "false")
                .containsEntry("management.logging.export.otlp.enabled", "false")
                .containsEntry("management.otlp.metrics.export.enabled", "false")
                .doesNotContainKey("management.opentelemetry.tracing.export.otlp.endpoint");
    }

    @Test
    @DisplayName("avec collecteur : /v1/traces ajouté une fois, en-têtes clé=valeur")
    void collectorArmsTheExport() {
        Map<String, Object> properties = TelemetryEnvironmentPostProcessor.properties("http://otel:4318/", "x-token=abc, tenant = graal");
        assertThat(properties).containsEntry("management.tracing.export.enabled", "true")
                .containsEntry("management.opentelemetry.tracing.export.otlp.endpoint", "http://otel:4318/v1/traces")
                .containsEntry("management.opentelemetry.tracing.export.otlp.headers.x-token", "abc")
                .containsEntry("management.opentelemetry.tracing.export.otlp.headers.tenant", "graal");
        assertThat(TelemetryEnvironmentPostProcessor.properties("http://otel:4318/v1/traces", null))
                .containsEntry("management.opentelemetry.tracing.export.otlp.endpoint", "http://otel:4318/v1/traces");
    }
}
