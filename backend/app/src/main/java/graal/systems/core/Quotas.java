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
    /** ADR 0120: the managed non-SQL data stores of a tenant. */
    String DATASTORES_MAX = "datastores.max";
    String ENDPOINTS_MAX = "endpoints.max";

    String EXPERIMENTS_MAX = "experiments.max";
    String EXPERIMENTRUNS_MAX = "experimentruns.max";

    // SEC-12 (2026-10-06): run resources, checked at launch (QuotaEnforcerJobEnricher).
    /** Runs in progress at once, per tenant (count). Seeded default: 100. */
    String RUN_MAX_PARALLEL = "run.max.parallel";
    /** CPU of ONE run (vCPU, sum of its pods). Seeded default: 4. */
    String JOB_CPU_MAX = "job.cpu.max";
    /** Memory of ONE run (GiB, sum of its pods). Seeded default: 10. */
    String JOB_MEMORY_MAX = "job.memory.max";
    /** CPU of all the tenant's runs in progress, the new one included (vCPU). Seeded default: 4. */
    String RUNS_CPU_MAX = "runs.cpu.max";
    /** Memory of all the tenant's runs in progress, the new one included (GiB). Seeded default: 16. */
    String RUNS_MEMORY_MAX = "runs.memory.max";

    // ADR 0105, lot H7 (2026-10-29): per-tenant ceilings of the YARN bridge, re-read on each container request
    // (YarnApplications); the global setting graal.yarn.max-* remains the upper bound and stands for a "default"
    // row.
    /** YARN containers in one request of the ApplicationMaster (count). Default: {@code graal.yarn.max-containers}. */
    String YARN_CONTAINERS_MAX = "yarn.containers.max";
    /** Memory of ONE YARN container (MiB). Default: {@code graal.yarn.max-container-memory-mb}. */
    String YARN_CONTAINER_MEMORY_MAX = "yarn.container.memory-mb.max";
    /** vCPU of ONE YARN container. Default: {@code graal.yarn.max-container-vcores}. */
    String YARN_CONTAINER_VCORES_MAX = "yarn.container.vcores.max";
}
