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
 * F9.8 (ADR 0053) : la propagation W3C ({@code traceparent}) reste armée quand l'EXPORT est coupé.
 *
 * <h2>Pourquoi</h2>
 * <p>Spring Boot 4.1 ne pose sa propagation OpenTelemetry ({@code OpenTelemetryPropagationConfigurations})
 * que sous {@code @ConditionalOnEnabledTracingExport} ; sinon il installe un {@code TextMapPropagator}
 * NEUTRE. Or {@link TelemetryEnvironmentPostProcessor} coupe l'export tant qu'aucun collecteur n'est
 * configuré : jusqu'ici, AUCUN client instrumenté n'émettait {@code traceparent} — mesuré le 2026-10-19
 * sur le vrai contexte (propagateur {@code NoopTextMapPropagator}, en-tête absent vers MLflow). L'ADR 0053
 * promettait « identifiants, propagation W3C » sans collecteur : c'est ce bean qui la tient.</p>
 *
 * <p>Collecteur configuré ({@code management.tracing.export.enabled=true}) : ce bean n'existe pas, la
 * propagation de Boot (W3C et bagages) s'applique telle quelle.</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(name = "management.tracing.export.enabled", havingValue = false)
public class TracePropagationConfiguration {

    @Bean
    public TextMapPropagator w3cTraceContextWithoutExport() {
        return W3CTraceContextPropagator.getInstance();
    }
}
