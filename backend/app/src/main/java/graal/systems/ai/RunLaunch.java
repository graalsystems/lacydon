package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Map;

/**
 * A run launch, as the compute guardrails judge it (2026-12-05): the principal, the job, and what the
 * run actually requests, once the instance type chosen at launch has been applied.
 *
 * @param instanceTypes  the instance types of ALL the pods of the run and their number
 * @param continuous     continuous job: no deadline
 * @param timeoutSeconds the deadline of the run (the job's timeout); never {@code null} for a non-continuous job
 */
public record RunLaunch(String tenantId, String principalId, String jobId, String projectId, String jobType,
                        Map<String, Integer> instanceTypes, boolean continuous, Long timeoutSeconds) {
}
