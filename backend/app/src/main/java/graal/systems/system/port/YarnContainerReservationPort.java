package graal.systems.system.port;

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
import graal.systems.system.adapter.YarnContainerSchedulerAdapter;
import reactor.core.publisher.Mono;

import java.util.List;

/** La réservation des conteneurs YARN d'un run au quota du locataire (ADR 0105, lot H7). */
public interface YarnContainerReservationPort {

    /**
     * Réserve les conteneurs pas encore enregistrés pour ce run, AVANT la création de leur pod : plafond cumulé de
     * l'application ({@code maxContainers}), puis somme des runs du locataire ({@code runs.cpu.max},
     * {@code runs.memory.max}). Refus : 400 {@code QUOTA_EXCEEDED} qui nomme la clé ; rien n'est écrit.
     */
    Mono<Void> reserve(Tenant tenant, Job job, JobRun run, String applicationId,
                       List<YarnContainerSchedulerAdapter.ContainerSpec> specs, int maxContainers);
}
