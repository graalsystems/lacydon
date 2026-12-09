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

/**
 * Le garde-fou de LANCEMENT d'un run, posé par un autre contexte (les garde-fous de calcul d'une politique d'agent,
 * contexte {@code ai}, 2026-12-05) : un pont d'{@code app}, {@code system} ne dépend d'aucun autre contexte.
 *
 * <p>Appelé par {@code JobManager} dans la transaction du lancement, APRÈS le choix du type d'instance du run et
 * AVANT toute écriture : un refus ne laisse ni run ni objet Kubernetes.</p>
 */
public interface RunLaunchGuardAdapter {

    /**
     * Permet le lancement, ou refuse par une {@code InternalException} nommée (403 {@code AGENT_*}, 429). Le
     * {@code Mono} rendu porte, s'il y en a une, l'ÉCHÉANCE à imposer au run (secondes), plus courte que celle du
     * job ; vide : rien à imposer.
     */
    Mono<Long> check(Tenant tenant, Job job, JobRun run);
}
