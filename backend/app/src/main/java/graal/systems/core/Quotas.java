package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

public interface Quotas {
    String SECRETS_MAX = "secrets.max";
    String PROJECTS_MAX = "projects.max";
    String BUCKETS_MAX = "buckets.max";
    String STREAMS_MAX = "streams.max";
    String USERS_MAX = "users.max";
    String JOBS_MAX = "jobs.max";
    String WORKFLOWS_MAX = "workflows.max";
    String BRIDGES_MAX = "bridges.max";
    String INFRASTRUCTURES_MAX = "infrastructures.max";

    String WORKSPACES_MAX = "workspaces.max";
    String DEVICES_MAX = "devices.max";
    String ENROLLMENTS_MAX = "enrollments.max";

    String DATAWAREHOUSES_MAX = "datawarehouses.max";
    /** ADR 0120 : les magasins gérés non SQL d'un locataire. */
    String DATASTORES_MAX = "datastores.max";
    String ENDPOINTS_MAX = "endpoints.max";

    String EXPERIMENTS_MAX = "experiments.max";
    String EXPERIMENTRUNS_MAX = "experimentruns.max";

    // SEC-12 (2026-10-06) : les ressources des runs, contrôlées au lancement (QuotaEnforcerJobEnricher).
    /** Runs en cours à la fois, par locataire (nombre). Défaut seedé : 100. */
    String RUN_MAX_PARALLEL = "run.max.parallel";
    /** CPU d'UN run (vCPU, somme de ses pods). Défaut seedé : 4. */
    String JOB_CPU_MAX = "job.cpu.max";
    /** Mémoire d'UN run (Gio, somme de ses pods). Défaut seedé : 10. */
    String JOB_MEMORY_MAX = "job.memory.max";
    /** CPU de tous les runs en cours du locataire, le nouveau compris (vCPU). Défaut seedé : 4. */
    String RUNS_CPU_MAX = "runs.cpu.max";
    /** Mémoire de tous les runs en cours du locataire, le nouveau compris (Gio). Défaut seedé : 16. */
    String RUNS_MEMORY_MAX = "runs.memory.max";

    // ADR 0105, lot H7 (2026-10-29) : plafonds du pont YARN par locataire, relus à chaque demande de conteneurs
    // (YarnApplications) ; le réglage global graal.yarn.max-* reste la borne haute et tient lieu de ligne « default ».
    /** Conteneurs YARN d'une demande de l'ApplicationMaster (nombre). Défaut : {@code graal.yarn.max-containers}. */
    String YARN_CONTAINERS_MAX = "yarn.containers.max";
    /** Mémoire d'UN conteneur YARN (Mio). Défaut : {@code graal.yarn.max-container-memory-mb}. */
    String YARN_CONTAINER_MEMORY_MAX = "yarn.container.memory-mb.max";
    /** vCPU d'UN conteneur YARN. Défaut : {@code graal.yarn.max-container-vcores}. */
    String YARN_CONTAINER_VCORES_MAX = "yarn.container.vcores.max";
}
