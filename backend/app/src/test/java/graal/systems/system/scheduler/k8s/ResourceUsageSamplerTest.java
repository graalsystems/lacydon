package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ResourceUsageSample;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.ContainerMetricsBuilder;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.PodMetrics;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.PodMetricsBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0053 : un relevé metrics.k8s.io devient des lignes rattachées à l'unité de graal du pod. */
class ResourceUsageSamplerTest {

    private static PodMetrics pod(String name, String... cpuAndMemory) {
        PodMetricsBuilder builder = new PodMetricsBuilder().withMetadata(new ObjectMetaBuilder().withName(name).build());
        for (int i = 0; i < cpuAndMemory.length; i += 2) {
            builder.addToContainers(new ContainerMetricsBuilder().withName("c" + i)
                    .withUsage(Map.of("cpu", new Quantity(cpuAndMemory[i]), "memory", new Quantity(cpuAndMemory[i + 1]))).build());
        }
        return builder.build();
    }

    @Test
    @DisplayName("run, espace, endpoint : rattachés par leurs labels ; conteneurs sommés ; un pod étranger est ignoré")
    void podsAreAttributedByLabels() {
        Instant at = Instant.parse("2026-10-10T10:00:00Z");
        List<ResourceUsageSample> samples = ResourceUsageSampler.samples(
                List.of(pod("run-pod", "250m", "128Mi", "500000000n", "64Mi"), pod("ws-pod", "1", "1Gi"),
                        pod("ep-pod", "100m", "10Mi"), pod("autre", "1", "1Gi"), pod("sans-locataire", "1", "1Gi")),
                Map.of("run-pod", Map.of("tenant_id", "acme", "run_id", "r1", "job_id", "j1", "project_id", "p1"),
                        "ws-pod", Map.of("tenant_id", "acme", "workspace_id", "w1"),
                        "ep-pod", Map.of("tenant_id", "acme", "endpoint_id", "e1", "project_id", "p1"),
                        "autre", Map.of("app", "x"),
                        "sans-locataire", Map.of("run_id", "r9")),
                at);
        assertThat(samples).containsExactly(
                new ResourceUsageSample("acme", "run", "r1", "p1", "j1", "run-pod", at, 750, 192L * 1024 * 1024),
                new ResourceUsageSample("acme", "workspace", "w1", null, null, "ws-pod", at, 1000, 1024L * 1024 * 1024),
                new ResourceUsageSample("acme", "endpoint", "e1", "p1", null, "ep-pod", at, 100, 10L * 1024 * 1024));
    }

    @Test
    @DisplayName("l'instant d'un relevé est arrondi au pas : deux répliques du même pas écrivent la même clé")
    void instantsAreTruncatedToTheStep() {
        assertThat(ResourceUsageSampler.truncate(Instant.parse("2026-10-10T10:00:47Z"), Duration.ofSeconds(30)))
                .isEqualTo(Instant.parse("2026-10-10T10:00:30Z"));
    }
}
