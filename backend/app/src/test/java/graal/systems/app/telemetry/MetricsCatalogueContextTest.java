package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContextTest;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The catalog of {@code graal-api}'s Prometheus {@code graal_*} metrics, compared with
 * {@code deploy/graal/observability/metrics.txt} — the list that dashboards and alerts read.
 * A renamed or removed name breaks this test before it breaks an alert in production.
 *
 * <ul>
 *   <li>The list is RENDERED from {@link GraalMeter} by a fresh Prometheus registry (each meter
 *       observed once): the real names of the exposition ({@code _total}, {@code _seconds_bucket}…),
 *       including those that no request of the test has made appear yet;</li>
 *   <li>{@code /actuator/prometheus} of the REAL context exposes no {@code graal_*} name outside this
 *       list (no meter built alongside the catalog).</li>
 * </ul>
 *
 * <p>Update after an INTENDED addition: {@code INVENTORY_UPDATE=true ./mvnw -pl app test
 * -Dtest=MetricsCatalogueContextTest -Dsurefire.failIfNoSpecifiedTests=false}, then review the diff.
 * CI reads this file in a partial clone: it is in {@code sparseCheckoutDirectories} of
 * {@code .operator/ci/pipelines/graal-jvm-application-pipeline.yaml}.</p>
 */
class MetricsCatalogueContextTest extends FullContextTest {

    /** Surefire working directory: backend/app. */
    static final Path REFERENCE = Path.of("..", "..", "deploy", "graal", "observability", "metrics.txt");
    private static final boolean UPDATE = Boolean.getBoolean("inventory.update")
            || Boolean.parseBoolean(System.getenv("INVENTORY_UPDATE"));

    private static final String HEADER = """
            # Prometheus graal_* metrics exposed by graal-api on /actuator/prometheus (VMPodScrape of the chart).
            # Rendered from the GraalMeter catalog (backend/app/.../core/metrics/GraalMeter.java) by
            # MetricsCatalogueContextTest; regenerate with INVENTORY_UPDATE=true, never edit by hand.
            # Tags: no tenant, project, job, run or user (MeterTagsContextTest).
            """;

    /** The names of the catalog's Prometheus series, sorted. */
    static List<String> rendered() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        for (GraalMeter meter : GraalMeter.values()) {
            String[] values = meter.tagKeys().stream().map(k -> "x").toArray(String[]::new);
            switch (meter.kind()) {
                case COUNTER -> meter.counter(registry, values).increment();
                case TIMER -> meter.timer(registry, values).record(java.time.Duration.ofSeconds(1));
                case GAUGE -> meter.gauge(registry, new AtomicInteger(1), AtomicInteger::get, values);
            }
        }
        return names(registry.scrape());
    }

    /** The names of the {@code graal_*} series of a Prometheus exposition (text), sorted and unique. */
    static List<String> names(String exposition) {
        Set<String> names = new TreeSet<>();
        for (String line : exposition.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int end = line.indexOf('{');
            if (end < 0) {
                end = line.indexOf(' ');
            }
            String name = end < 0 ? line : line.substring(0, end);
            if (name.startsWith("graal_")) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }

    @Test
    @DisplayName("deploy/graal/observability/metrics.txt is the rendering of the GraalMeter catalog")
    void theReferenceIsTheRenderedCatalogue() throws IOException {
        List<String> rendered = rendered();
        assertThat(rendered).as("catalogue render").isNotEmpty().allMatch(n -> n.startsWith("graal_"));
        if (UPDATE) {
            Files.createDirectories(REFERENCE.getParent());
            Files.writeString(REFERENCE, HEADER + String.join("\n", rendered) + "\n", StandardCharsets.UTF_8);
            return;
        }
        assertThat(REFERENCE).as("reference (INVENTORY_UPDATE=true to create it)").exists();
        List<String> expected = Files.readAllLines(REFERENCE, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .toList();
        assertThat(rendered).as("catalog rendered against %s (INVENTORY_UPDATE=true after an intended change, then review the diff)", REFERENCE)
                .containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("/actuator/prometheus of the real context exposes no graal_* outside the catalog")
    void theApplicationExposesOnlyCataloguedNames() {
        // One request served: http.server.requests exists, with its SLO thresholds (application.yml).
        this.client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();
        // The full exposition exceeds the client's default 256 KiB once the suite has run (one series
        // of buckets per served route): buffer enlarged for THIS test.
        EntityExchangeResult<String> scrape = this.client.mutate()
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build()
                .get().uri("/actuator/prometheus").exchange()
                .expectBody(String.class).returnResult();
        assertThat(scrape.getStatus().value()).as(scrape.getResponseBody()).isEqualTo(200);
        List<String> exposed = names(scrape.getResponseBody());
        assertThat(exposed).as("graal_* exposed at startup (leader gauge, audit, usage readings)")
                .contains("graal_cluster_leader", "graal_run_watcher_watches", "graal_audit_actions_total", "graal_metrics_samples_total");
        assertThat(rendered()).as("catalogue").containsAll(exposed);
        // Dashboards (p95 per route) read these buckets: 8 fixed thresholds, from 50 ms to 10 s.
        assertThat(scrape.getResponseBody()).as("SLO buckets of the served HTTP requests")
                .contains("http_server_requests_seconds_bucket{")
                .contains("le=\"0.05\"").contains("le=\"0.25\"").contains("le=\"2.5\"").contains("le=\"10.0\"");
        assertThat(Arrays.stream(GraalMeter.values()).map(GraalMeter::meterName)).allMatch(n -> n.startsWith("graal."));
    }
}
