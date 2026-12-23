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

import java.util.Optional;

/**
 * The STANDALONE Flink cluster of a run (ADR 0044, second step): one JobManager and
 * {@code taskManagers} TaskManagers, created by graal-api FOR the run (Deployments and Service of the run,
 * owned by its Job) and deleted when it ends. The run's pod (the Job) is only the client that submits:
 * {@code flink run -m <jobmanager>} for a {@code flink} job, the Beam driver ({@code FlinkRunner})
 * for a {@code beam} job.
 *
 * <p>When does a run have one?</p>
 * <ul>
 *   <li>{@code flink}: {@code number_task_managers} ≥ 1. Absent or 0: LOCAL mode, a single pod
 *       ({@code flink run -t local});</li>
 *   <li>{@code beam}: {@code runner = flink} ({@code number_task_managers} absent = 1).</li>
 * </ul>
 * <p>Instance types: {@code job_manager_instance_type} and {@code task_manager_instance_type}, failing that
 * {@code instance_type}. The SAME computation serves the scheduler, the quotas
 * ({@link RunFootprint}) and billing ({@code EventManager.getInstanceTypes}).</p>
 */
public record FlinkClusterSpec(String jobManagerInstanceType, String taskManagerInstanceType, int taskManagers) {

    /** Beyond this, a run would reserve an unreasonable share of the namespace: 400 at creation. */
    public static final int MAX_TASK_MANAGERS = 16;

    public static Optional<FlinkClusterSpec> of(Options options) {
        if (options instanceof FlinkOptions flink) {
            int count = taskManagers(flink.getNumberTaskManagers());
            return count <= 0 ? Optional.empty() : Optional.of(new FlinkClusterSpec(
                    first(flink.getJobManagerInstanceType(), flink.getInstanceType()),
                    first(flink.getTaskManagerInstanceType(), flink.getInstanceType()), count));
        }
        if (options instanceof BeamOptions beam && BeamOptions.FLINK.equalsIgnoreCase(StringUtils.trimToEmpty(beam.getRunner()))) {
            int count = beam.getNumberTaskManagers() == null ? 1 : beam.getNumberTaskManagers();
            return Optional.of(new FlinkClusterSpec(
                    first(beam.getJobManagerInstanceType(), beam.getInstanceType()),
                    first(beam.getTaskManagerInstanceType(), beam.getInstanceType()), Math.max(1, count)));
        }
        return Optional.empty();
    }

    /**
     * {@code number_task_managers} is a string in {@code FlinkOptions} (legacy) and a number in the
     * contract: empty = 0 (local mode). A value that is not an integer raises
     * {@link IllegalArgumentException}, which job creation returns as 400.
     */
    public static int taskManagers(String value) {
        if (StringUtils.isBlank(value)) {
            return 0;
        }
        String trimmed = value.trim();
        // The contract declares it "number": a JSON client may send 2.0.
        if (trimmed.endsWith(".0")) {
            trimmed = trimmed.substring(0, trimmed.length() - 2);
        }
        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("number_task_managers: an integer is expected, got '" + value + "'");
        }
    }

    private static String first(String preferred, String fallback) {
        return StringUtils.isNotBlank(preferred) ? preferred : fallback;
    }
}
