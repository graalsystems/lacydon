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
 * A usage sample of ONE pod of {@code graal-run} (ADR 0053): what the {@code metrics.k8s.io} API
 * measures for it, attached to the graal unit that created it — a run, a workspace or a
 * serving endpoint — through the labels that graal-api sets on its pods.
 *
 * @param scopeType     {@link #RUN}, {@link #WORKSPACE} or {@link #ENDPOINT}
 * @param scopeId       the identifier of the run, workspace or endpoint
 * @param projectId     the project, if known ({@code project_id} label)
 * @param jobId         the job of a run ({@code job_id} label)
 * @param at            the instant of the sample, rounded to the sampler step
 * @param cpuMillicores the sum of the pod's containers, in millicores
 * @param memoryBytes   the sum of the pod's containers (working set), in bytes
 */
public record ResourceUsageSample(String tenantId, String scopeType, String scopeId, String projectId, String jobId,
                                  String pod, Instant at, long cpuMillicores, long memoryBytes) {

    public static final String RUN = "run";
    public static final String WORKSPACE = "workspace";
    public static final String ENDPOINT = "endpoint";
}
