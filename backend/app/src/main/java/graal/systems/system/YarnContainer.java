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
 * A YARN container of a run (ADR 0105, lot H7): a {@code <key>-yc-<slot>} pod created for the
 * ApplicationMaster
 * of a distributed application of the bridge. Reserved against the run quota BEFORE the pod is created,
 * billed at the end of the run.
 *
 * @param vcores       requested vCPU (= {@code requests.cpu} of the pod)
 * @param memoryMb     memory of the YARN container
 * @param podMemoryMb  memory of the pod (container + emulated NodeManager, = {@code requests.memory})
 * @param instanceType catalog instance type that covers it, chosen at creation (billing), or {@code null}
 */
public record YarnContainer(String tenantId, String runId, String jobId, String applicationId, String slot, int vcores,
                            long memoryMb, long podMemoryMb, String instanceType, Instant created) {

    /** The thousandths of vCPU reserved against the quota. */
    public long milliCpus() {
        return this.vcores * 1000L;
    }
}
