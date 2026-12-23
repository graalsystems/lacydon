package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.TextMapPropagator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * F9.8 (ADR 0053): W3C propagation ({@code traceparent}) stays armed when EXPORT is off.
 *
 * <h2>Why</h2>
 * <p>Spring Boot 4.1 only sets up its OpenTelemetry propagation ({@code OpenTelemetryPropagationConfigurations})
 * under {@code @ConditionalOnEnabledTracingExport}; otherwise it installs a NO-OP
 * {@code TextMapPropagator}. Now {@link TelemetryEnvironmentPostProcessor} switches export off as long as no
 * collector is configured: until now, NO instrumented client emitted {@code traceparent} — measured on
 * 2026-10-19 on the real context (propagator {@code NoopTextMapPropagator}, header absent toward MLflow).
 * ADR 0053 promised "identifiers, W3C propagation" without a collector: this bean keeps that promise.</p>
 *
 * <p>Collector configured ({@code management.tracing.export.enabled=true}): this bean does not exist, Boot's
 * propagation (W3C and baggage) applies as is.</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(name = "management.tracing.export.enabled", havingValue = false)
public class TracePropagationConfiguration {

    @Bean
    public TextMapPropagator w3cTraceContextWithoutExport() {
        return W3CTraceContextPropagator.getInstance();
    }
}
