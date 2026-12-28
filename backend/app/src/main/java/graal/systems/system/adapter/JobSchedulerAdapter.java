package graal.systems.system.adapter;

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

import graal.systems.system.*;
import graal.systems.core.FirewallRule;
import graal.systems.core.Tenant;
import org.springframework.data.util.Pair;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

public interface JobSchedulerAdapter {

    Mono<String> findRemoteStatusByJobAndRun(Tenant tenant, Job job, JobRun jobRun);

    Mono<JobRun> run(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules);

    Mono<Map<String, Object>> scheduleInfo(Tenant tenant, Job job);

    /**
     * The Kubernetes cleanup of a project being deleted: its {@code runs} say where its runs ran
     * (infrastructures, devices; {@link JobRepositoryAdapter#findRunTargetsByProject}). An unreachable target
     * does not prevent the deletion: its remaining objects are named in the log (2026-11-25).
     */
    Mono<Void> cleanForProject(Tenant tenant, Project project, List<JobRun> runs);

    /**
     * The Kubernetes cleanup of a job being deleted: its {@code runs} say where it ran (infrastructures,
     * devices). An unreachable target does not prevent the deletion: its remaining objects are named in the log.
     */
    Mono<Void> cleanForJob(Tenant tenant, Job job, List<JobRun> runs);

    Mono<Void> cleanForRun(Tenant tenant, Job job, JobRun jobRun);

    Mono<Void> prepareTarget(Tenant tenant);

    /**
     * The {@code clean-tenant} action: the tenant's objects whose job or run is unknown in the database, in ONE
     * pass. Recent objects are never targeted (security review of K4, 2026-11-25: the row of a run is only
     * visible at commit, after its objects are created).
     */
    default Mono<Void> cleanTarget(Tenant tenant) {
        return cleanTarget(tenant, candidate -> true);
    }

    /**
     * The same cleanup, each deletion subject to {@code confirmed}: the key of a candidate (tenant, namespace,
     * job, run or {@code *}); false = left for this pass. The PERIODIC cleanup only deletes there what it
     * already saw as unknown at the previous pass ({@code OrphanRunObjectsSweeper}).
     */
    Mono<Void> cleanTarget(Tenant tenant, java.util.function.Predicate<String> confirmed);

    Mono<Void> updateStatus(Tenant tenant);

    Mono<Job> prepareJob(Tenant tenant, Job job);

    Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, String cursor);

    Flux<String> getFiles(Tenant tenant, Job job, JobRun jobRun);

    /** The file of a run that carries the values of the job's secrets: only the identity of the job asks for it. */
    String SECRETS_FILE = "unseal.properties";

    Mono<Pair<String, byte[]>> getFile(Tenant tenant, Job job, JobRun jobRun, String filename);

    Mono<Services> findServicesByInfrastructure(Infrastructure infrastructure);
}
