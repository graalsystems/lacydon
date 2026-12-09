package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Un conteneur YARN d'un run (ADR 0105, lot H7) : un pod {@code <clé>-yc-<slot>} créé pour l'ApplicationMaster d'une
 * application répartie du pont. Réservé au quota des runs AVANT la création du pod, facturé à la fin du run.
 *
 * @param vcores       vCPU demandés (= {@code requests.cpu} du pod)
 * @param memoryMb     mémoire du conteneur YARN
 * @param podMemoryMb  mémoire du pod (conteneur + NodeManager émulé, = {@code requests.memory})
 * @param instanceType type d'instance du catalogue qui le couvre, choisi à la création (facturation), ou {@code null}
 */
public record YarnContainer(String tenantId, String runId, String jobId, String applicationId, String slot, int vcores,
                            long memoryMb, long podMemoryMb, String instanceType, Instant created) {

    /** Les millièmes de vCPU réservés au quota. */
    public long milliCpus() {
        return this.vcores * 1000L;
    }
}
