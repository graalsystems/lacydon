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

/** Les contrôles du lancement d'un run qui ne demandent ni base ni cluster (lot L05). */
public final class RunLaunchChecks {

    private RunLaunchChecks() {
    }

    /**
     * Les refus du LANCEMENT (lot L05), avant toute écriture et tout objet Kubernetes : type
     * d'instance choisi inconnu, non autorisé sur la cible ou sans carte pour un job GPU (F4.2) ; job
     * GPU sur une cible qui ne déclare aucun nœud GPU, ou sur un type d'instance sans carte (F4.3) —
     * 400 nommé, jamais un 501 ni un pod {@code Pending} pour toujours.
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
