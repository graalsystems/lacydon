package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.util.Map;
import java.util.Optional;

/** The checks of a run launch that need neither a database nor a cluster (lot L05). */
public final class RunLaunchChecks {

    private RunLaunchChecks() {
    }

    /**
     * The LAUNCH refusals (lot L05), before any write and any Kubernetes object: chosen instance
     * type unknown, not allowed on the target or without a card for a GPU job (F4.2); GPU
     * job on a target that declares no GPU node, or on an instance type without a card (F4.3) —
     * explicit 400, never a 501 or a {@code Pending} pod forever.
     */
    public static RuntimeException refusal(JobRun jobRun, WithTargetAndMetadata target, Job job, Map<String, InstanceType> catalogue) {
        RuntimeException refused = RunInstanceType.refusal(jobRun.getInstanceType(), catalogue, target, job);
        if (refused != null || job.getOptions() == null || !job.getOptions().isGpu()) {
            return refused;
        }
        Optional<GpuScheduling> gpu;
        try {
            gpu = GpuScheduling.of(target);
        } catch (IllegalArgumentException e) {
            return StandardErrorCodes.GPU_UNAVAILABLE.wrapAsException("target " + target.getId() + " has an invalid GPU configuration: " + e.getMessage());
        }
        if (gpu.isEmpty()) {
            return StandardErrorCodes.GPU_UNAVAILABLE.wrapAsException("target " + target.getId()
                    + " declares no GPU node (metadata.gpu.enabled): the run would never be scheduled");
        }
        String podType = StringUtils.isNotBlank(jobRun.getInstanceType()) ? jobRun.getInstanceType().trim()
                : GpuScheduling.podInstanceType(job.getOptions());
        InstanceType type = podType == null ? null : catalogue.get(podType);
        if (type == null || type.getGpus() < 1) {
            return StandardErrorCodes.INVALID_DEFINITION.wrapAsException("instance type " + podType + " has no GPU, the job asks for one");
        }
        return null;
    }

}
