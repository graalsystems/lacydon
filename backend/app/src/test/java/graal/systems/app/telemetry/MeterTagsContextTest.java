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
 * La cardinalité des métriques sur le VRAI contexte : après quelques requêtes (anonyme, authentifiée,
 * refusée), AUCUN compteur du registre — métier, HTTP, JVM, R2DBC — ne porte une clé de tag qui nomme
 * un locataire, un run, un job, un utilisateur ou un projet ; les métriques {@code graal.*} portent
 * exactement les clés de leur ligne du catalogue {@link GraalMeter}, et le tag {@code uri} des requêtes
 * HTTP est un GABARIT, jamais un chemin avec ses identifiants.
 */
class MeterTagsContextTest extends FullContextTest {

    /** Les deux locataires de {@link FullContext} : sans eux, le jeton de la requête authentifiée n'a pas de realm. */
    @BeforeEach
    void twoTenants() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("aucune clé tenant*, run*, job_id, user*, project* ; graal.* = clés du catalogue ; uri = gabarit")
    void noHighCardinalityTagKeys() {
        this.client.get().uri("/api/v1/projects/c7-projet-a")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .accept(MediaType.ALL)
                .exchange()
                .expectStatus().isOk();
        this.client.get().uri("/api/v1/projects/c7-projet-a")
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange()
                .expectStatus().isUnauthorized();
        this.client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();

        MeterRegistry registry = this.context.getBean(MeterRegistry.class);
        List<Meter> meters = registry.getMeters();
        assertThat(meters).as("registre peuplé").isNotEmpty();

        Map<String, GraalMeter> catalogue = Arrays.stream(GraalMeter.values())
                .collect(Collectors.toMap(GraalMeter::meterName, Function.identity()));
        Set<String> offending = new TreeSet<>();
        for (Meter meter : meters) {
            GraalMeter entry = catalogue.get(meter.getId().getName());
            if (entry != null && entry.boundedPerJob()) {
                continue; // séries par job BORNÉES (max-series), l'exception déclarée du catalogue
            }
            for (Tag tag : meter.getId().getTags()) {
                if (MeterTagRules.forbidden(tag.getKey())) {
                    offending.add(meter.getId().getName() + "{" + tag.getKey() + "}");
                }
            }
        }
        assertThat(offending).as("clés de tag à forte cardinalité").isEmpty();
        assertThat(Arrays.stream(GraalMeter.values()).filter(GraalMeter::boundedPerJob).map(GraalMeter::meterName))
                .as("l'exception reste limitée au suivi de service")
                .containsExactlyInAnyOrder("graal.run.duration", "graal.run.last.success.timestamp.seconds");

        for (Meter meter : meters) {
            String name = meter.getId().getName();
            if (!name.startsWith("graal.")) {
                continue;
            }
            assertThat(catalogue).as("%s : hors du catalogue GraalMeter", name).containsKey(name);
            assertThat(meter.getId().getTags()).extracting(Tag::getKey).as(name)
                    .containsExactlyInAnyOrderElementsOf(catalogue.get(name).tagKeys());
        }

        Set<String> uris = meters.stream()
                .filter(m -> m.getId().getName().equals("http.server.requests"))
                .map(m -> m.getId().getTag("uri"))
                .collect(Collectors.toCollection(TreeSet::new));
        assertThat(uris).as("tag uri des requêtes servies").isNotEmpty().noneMatch(uri -> uri != null && uri.contains("c7-projet-a"));
    }
}
