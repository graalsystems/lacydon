package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.metrics.MeterTagRules;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Metric cardinality on the REAL context: after a few requests (anonymous, authenticated,
 * refused), NO meter of the registry — business, HTTP, JVM, R2DBC — carries a tag key that names
 * a tenant, a run, a job, a user or a project; the {@code graal.*} metrics carry
 * exactly the keys of their line in the {@link GraalMeter} catalog, and the {@code uri} tag of HTTP
 * requests is a TEMPLATE, never a path with its ids.
 */
class MeterTagsContextTest extends FullContextTest {

    /** The two tenants of {@link FullContext}: without them, the authenticated request's token has no realm. */
    @BeforeEach
    void twoTenants() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("no tenant*, run*, job_id, user*, project* key; graal.* = catalog keys; uri = template")
    void noHighCardinalityTagKeys() {
        this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk();
        this.client.get().uri("/api/v1/projects/c7-project-a")
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange()
                .expectStatus().isUnauthorized();
        this.client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();

        MeterRegistry registry = this.context.getBean(MeterRegistry.class);
        List<Meter> meters = registry.getMeters();
        assertThat(meters).as("populated registry").isNotEmpty();

        Map<String, GraalMeter> catalogue = Arrays.stream(GraalMeter.values())
                .collect(Collectors.toMap(GraalMeter::meterName, Function.identity()));
        Set<String> offending = new TreeSet<>();
        for (Meter meter : meters) {
            GraalMeter entry = catalogue.get(meter.getId().getName());
            if (entry != null && entry.boundedPerJob()) {
                continue; // per-job series BOUNDED (max-series), the catalog's declared exception
            }
            for (Tag tag : meter.getId().getTags()) {
                if (MeterTagRules.forbidden(tag.getKey())) {
                    offending.add(meter.getId().getName() + "{" + tag.getKey() + "}");
                }
            }
        }
        assertThat(offending).as("high-cardinality tag keys").isEmpty();
        assertThat(Arrays.stream(GraalMeter.values()).filter(GraalMeter::boundedPerJob).map(GraalMeter::meterName))
                .as("the exception stays limited to service monitoring")
                .containsExactlyInAnyOrder("graal.run.duration", "graal.run.last.success.timestamp.seconds");

        for (Meter meter : meters) {
            String name = meter.getId().getName();
            if (!name.startsWith("graal.")) {
                continue;
            }
            assertThat(catalogue).as("%s: not in the GraalMeter catalog", name).containsKey(name);
            assertThat(meter.getId().getTags()).extracting(Tag::getKey).as(name)
                    .containsExactlyInAnyOrderElementsOf(catalogue.get(name).tagKeys());
        }

        Set<String> uris = meters.stream()
                .filter(m -> m.getId().getName().equals("http.server.requests"))
                .map(m -> m.getId().getTag("uri"))
                .collect(Collectors.toCollection(TreeSet::new));
        assertThat(uris).as("uri tag of the served requests").isNotEmpty().noneMatch(uri -> uri != null && uri.contains("c7-project-a"));
    }
}
