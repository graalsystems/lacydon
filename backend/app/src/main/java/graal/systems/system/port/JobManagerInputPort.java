package graal.systems.system.port;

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
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.util.Pair;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface JobManagerInputPort {

    Mono<Job> createJob(Tenant tenant, Project project, Job job);

    Mono<Job> deleteJobByJobId(Tenant tenant, String jobId);

    Flux<Job> findAllJobs(Tenant tenant, Optional<String> type);

    Mono<Page<Job>> findJobs(Tenant tenant, Optional<String> type, Pageable pageRequest);

    Mono<Job> findJobByJobId(Tenant tenant, String jobId);

    Mono<JobRun> createRunForJob(Tenant tenant, String jobId, JobRun jobRun);

    /**
     * Lot L07 (F2.4) : un run d'APERÇU d'un job low-code — le chemin de {@link #createRunForJob}
     * (droit {@code /run/create}, quotas, secrets, egress, définition figée), avec {@code definition}
     * et {@code mode} à la place de ceux du job, en mémoire seulement.
     */
    default Mono<JobRun> createPreviewRun(Tenant tenant, String jobId, JobRun jobRun, tools.jackson.databind.JsonNode definition, String mode) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("lowcode.preview"));
    }

//    Mono<Void> fetchThenUpdateStatus(Tenant tenant, String jobId, String runId);

    Flux<JobRun> findRunsByJobId(Tenant tenant, String jobId);

    Mono<JobRun> findRunByJobIdAndRunId(Tenant tenant, String jobId, String runId);

    Mono<JobRun> updateRun(Tenant tenant, String jobId, String runId);

    Mono<JobRun> deleteRunByJobIdAndRunId(Tenant tenant, String jobId, String runId);

    Flux<String> getFiles(Tenant tenant, String jobId, String runId);

    Mono<Pair<String, byte[]>> getFile(Tenant tenant, String jobId, String runId, String filename);

    default Flux<RunWithJob> findLatestRuns(Tenant tenant, Integer number, Optional<String> status) {
        return findLatestRuns(tenant, number, status, Optional.empty());
    }

    /** {@code externalRef} : seulement les runs lancés avec cette référence externe ({@link ExternalRefs}). */
    Flux<RunWithJob> findLatestRuns(Tenant tenant, Integer number, Optional<String> status, Optional<String> externalRef);

    Mono<RunStats> getStatsByJobId(Tenant tenant, Job job);

    Mono<Page<Job>> findJobsByProject(Tenant tenant, Project project, Optional<String> type, Pageable pageRequest);

    Mono<JobRun> updateRun(Tenant tenant, Job j, JobRun oldJobRun, JobRun newJobRun);

    Mono<Job> updateJob(Tenant tenant, Job oldJob, Job newJob);

    default Flux<RunWithJob> findLatestRunsByProject(Tenant tenant, Project project, Integer number, Optional<String> status) {
        return findLatestRunsByProject(tenant, project, number, status, Optional.empty());
    }

    Flux<RunWithJob> findLatestRunsByProject(Tenant tenant, Project project, Integer number, Optional<String> status, Optional<String> externalRef);
}
