package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ProductType;
import graal.systems.core.Usage;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.ResourceUsage;
import graal.systems.system.YarnContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0105, lot H7 : les conteneurs YARN d'un run comptent dans l'usage courant et sont facturés à sa fin. */
class RunUsageYarnContainersTest {

    static final Instant STARTED = Instant.parse("2026-11-01T10:00:00Z");

    static YarnContainer container(String slot, Instant created, String type) {
        return new YarnContainer("t1", "run-1", "job-1", "application_1_1", slot, 2, 3500, 3884, type, created);
    }

    @Test
    @DisplayName("une ligne INSTANCE par conteneur, de max(réservation, démarrage) à la fin ; sans type, rien")
    void billed() {
        Job job = new Job();
        job.setProjectId("p1");
        JobRun run = new JobRun();
        run.setInfrastructureId("infra");
        List<Usage> usages = RunUsage.containerUsages(job, run, "job-1", "run-1", List.of(
                container("c0", STARTED.plusSeconds(600), "m"), container("c1", STARTED.minusSeconds(60), "m"),
                container("c2", STARTED, null)), STARTED, STARTED.plusSeconds(3600));
        assertThat(usages).extracting(Usage::getQuantity).containsExactly(50L, 60L);
        assertThat(usages.get(0).getProductType()).isEqualTo(ProductType.INSTANCE);
        assertThat(usages.get(0).getProductReference()).isEqualTo("m");
        assertThat(usages.get(0).getDimensions()).containsEntry("source", "yarn-container").containsEntry("yarn_slot", "c0")
                .containsEntry("run_id", "run-1");
    }

    @Test
    @DisplayName("l'usage courant compte la request des pods de conteneurs (vcores, mémoire + NodeManager)")
    void counted() {
        ResourceUsage usage = ResourceUsageManager.usage(Map.<String, InstanceType>of(), List.of(), List.of(), List.of(),
                List.of(container("c0", STARTED, "m"), container("c1", STARTED, "m")));
        assertThat(usage.milliCpus()).isEqualTo(4000);
        assertThat(usage.memoryMb()).isEqualTo(7768);
    }
}
