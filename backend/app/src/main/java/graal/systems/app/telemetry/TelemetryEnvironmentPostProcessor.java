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
 * F9.8 (ADR 0053) : l'export OTLP des traces de graal-api est ARMÉ si, et seulement si, un collecteur
 * est configuré ({@code graal.otel.exporter.endpoint} ← {@code GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT}).
 *
 * <h2>Pourquoi un post-processeur et pas trois lignes d'{@code application.yml}</h2>
 * <p>Spring Boot crée l'exportateur OTLP dès que {@code management.opentelemetry.tracing.export.otlp.endpoint}
 * EXISTE — un {@code ${GRAAL_…:}} vide compte comme présent (une valeur vide n'est pas « pas de valeur »,
 * règle 7 de {@code backend/CLAUDE.md}). L'exportateur viserait alors une URL vide et journaliserait
 * une erreur à chaque lot de spans. Ici, la propriété de Boot n'est posée que si l'adresse n'est pas
 * vide ; sinon {@code management.tracing.export.enabled=false} : les traces existent (identifiants
 * dans les journaux, propagation W3C vers les appels sortants et les runs), rien ne part sur le réseau.
 * L'export des JOURNAUX et des MÉTRIQUES en OTLP reste coupé : les journaux vont sur la sortie standard
 * (Loki), les métriques sont lues par VictoriaMetrics sur {@code /actuator/prometheus}.</p>
 *
 * <p>L'adresse est la racine OTLP/HTTP du collecteur ; {@code /v1/traces} est ajouté s'il manque.</p>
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
        // Les journaux ne partent jamais en OTLP : la sortie standard est la source (Loki).
        properties.put("management.logging.export.otlp.enabled", "false");
        // Les MÉTRIQUES non plus : VictoriaMetrics les lit sur /actuator/prometheus (VMPodScrape du chart).
        // Sans cette ligne, micrometer-registry-otlp poussait chaque minute vers localhost:4318 et
        // journalisait un WARN « Failed to publish metrics to OTLP receiver » (dev, 2026-10-15).
        properties.put("management.otlp.metrics.export.enabled", "false");
        String root = endpoint == null ? "" : endpoint.trim();
        if (root.isEmpty()) {
            properties.put("management.tracing.export.enabled", "false");
            return properties;
        }
        String traces = root.endsWith("/v1/traces") ? root : root.replaceAll("/+$", "") + "/v1/traces";
        properties.put("management.tracing.export.enabled", "true");
        properties.put("management.opentelemetry.tracing.export.otlp.endpoint", traces);
        // `clé=valeur,clé=valeur` (convention OTEL_EXPORTER_OTLP_HEADERS) : un jeton de collecteur vient du coffre.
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

    /** Après le chargement des fichiers de configuration (ConfigDataEnvironmentPostProcessor). */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
