package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Les conteneurs YARN d'une application soumise au pont, en mode réparti (ADR 0054, phase 2) : chacun est un
 * pod du run de l'application, créé à la demande de l'ordonnanceur émulé. L'adaptateur Kubernetes crée un Job
 * d'un pod par conteneur, possédé par le Job principal du run, sous la NetworkPolicy du run.
 */
public interface YarnContainerSchedulerAdapter {

    /** Un conteneur demandé : son slot ({@code c<N>}), sa mémoire (Mo) et ses cœurs. */
    record ContainerSpec(String slot, long memoryMb, int vcores) {
    }

    /**
     * Crée les pods des conteneurs demandés pour le run (déjà lancé) de l'application {@code applicationId}.
     * Rend le nombre de pods créés ; un slot déjà créé n'est pas recréé.
     */
    Mono<Integer> createYarnContainers(Tenant tenant, Job job, JobRun run, String applicationId, List<ContainerSpec> specs);
}
