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
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * La fin d'un run de CONSTRUCTION d'image de runtime (ADR 0097) : {@code EventManager} la signale, le domaine des
 * runtimes épingle l'image produite dans sa version. Port à part pour que {@code EventManager} ne dépende pas de
 * {@code RuntimeManager} (qui dépend lui-même du gestionnaire de jobs).
 */
public interface RuntimeBuildResultsPort {

    /**
     * @param results les résultats publiés par le run ({@code GRAAL_RUN_RESULTS}) ; rien n'est fait pour un job qui
     *                n'est pas une construction
     */
    Mono<Void> recordBuild(Tenant tenant, Job job, JobRun run, Map<String, Object> results);
}
