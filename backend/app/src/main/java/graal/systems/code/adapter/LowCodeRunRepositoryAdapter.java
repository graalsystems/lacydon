package graal.systems.code.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * The low-code definition of a run, read FROM THE JOB (fix of 2026-09-29,
 * {@code fix/lowcode-definition}). The {@code low-code} init container no longer carries the
 * definition: it was pasted into the container command, hence readable with
 * {@code kubectl get pod -o yaml} from {@code graal-run}. It now only sends the reference
 * {@code (job_id, run_id)} of its run; the server re-reads the stored definition.
 */
public interface LowCodeRunRepositoryAdapter {

    /**
     * The run {@code runId} of job {@code jobId}, if it exists and the job is a low-code job;
     * empty otherwise.
     */
    Mono<LowCodeRun> findLowCodeRun(Tenant tenant, String jobId, String runId);

    /**
     * @param identityId the identity under which the job runs: only it can download the code
     * @param mode       the target language of the job ({@code pandas}, {@code pyspark}…)
     * @param definition the DAG, as JSON
     */
    record LowCodeRun(String identityId, String mode, String definition) {
    }
}
