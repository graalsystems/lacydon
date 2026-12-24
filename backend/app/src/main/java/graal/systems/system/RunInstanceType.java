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

import java.util.List;
import java.util.Map;

/**
 * The instance type chosen AT LAUNCH of a run ({@code JobRun.instance_type}, F4.2, lot L05).
 *
 * <p>It replaces, for THIS run only, the job's instance type and those of its roles (workers,
 * master, server, scheduler of a distributed training; Spark driver and executors; Dask and Ray driver and
 * workers; Flink JobManager and TaskManagers): a single pod template, a single
 * size. The stored job is not modified. The SAME replacement serves at launch (pod limits), for the
 * quota ({@code RunFootprint}) and for billed usage ({@code EventManager}): a run is counted at the
 * size it actually asked for.</p>
 */
public final class RunInstanceType {

    private RunInstanceType() {
    }

    /**
     * Sets the chosen type on the job options IN MEMORY (the job of the launch or of the event,
     * re-read from the database each time). Without a choice, does nothing.
     */
    public static Job applyTo(Job job, JobRun run) {
        String chosen = run == null ? null : StringUtils.trimToNull(run.getInstanceType());
        if (chosen == null || job == null || job.getOptions() == null) {
            return job;
        }
        Options options = job.getOptions();
        options.setInstanceType(chosen);
        switch (options) {
            case TensorflowOptions o -> o.setReplicaInstanceType(chosen);
            case PytorchOptions o -> {
                o.setMasterInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case XgboostOptions o -> {
                o.setMasterInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case MxnetOptions o -> {
                o.setSchedulerInstanceType(chosen);
                o.setServerInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case SparkOptions o -> {
                o.setDriverInstanceType(chosen);
                o.setExecutorInstanceType(chosen);
            }
            case DaskOptions o -> {
                o.setDriverInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case RayOptions o -> {
                o.setDriverInstanceType(chosen);
                o.setWorkerInstanceType(chosen);
            }
            case FlinkOptions o -> {
                o.setJobManagerInstanceType(chosen);
                o.setTaskManagerInstanceType(chosen);
            }
            case LowCodeOptions o -> o.setExecutorInstanceType(chosen);
            default -> {
            }
        }
        return job;
    }

    /**
     * The refusal of a chosen type, or {@code null} if it is acceptable: it must exist in the catalog,
     * be among the types allowed on the target when it declares some, and carry cards if the
     * job asks for them.
     */
    public static RuntimeException refusal(String chosen, Map<String, InstanceType> catalogue, WithTargetAndMetadata target, Job job) {
        if (StringUtils.isBlank(chosen)) {
            return null;
        }
        InstanceType type = catalogue == null ? null : catalogue.get(chosen.trim());
        if (type == null) {
            return StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(chosen);
        }
        List<String> allowed = allowedOn(target);
        if (allowed != null && !allowed.isEmpty() && !allowed.contains(type.getId())) {
            return StandardErrorCodes.INSTANCE_TYPE_NOT_ALLOWED.wrapAsException(type.getId(), target.getId());
        }
        if (job != null && job.getOptions() != null && job.getOptions().isGpu() && type.getGpus() < 1) {
            return StandardErrorCodes.INVALID_DEFINITION.wrapAsException("instance type " + type.getId() + " has no GPU, the job asks for one");
        }
        return null;
    }

    private static List<String> allowedOn(WithTargetAndMetadata target) {
        if (target instanceof Infrastructure infrastructure) {
            return infrastructure.getAllowedInstanceTypes();
        }
        if (target instanceof Device device) {
            return device.getAllowedInstanceTypes();
        }
        return null;
    }
}
