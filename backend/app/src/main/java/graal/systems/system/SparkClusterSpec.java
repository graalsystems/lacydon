package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Optional;

/**
 * The standalone Spark cluster of a run (ADR 0047): the ONLY computation, read by the scheduler ({@code
 * SparkDistributedMode}), quotas ({@link RunFootprint}) and billing ({@code EventManager}), on the model of
 * {@link FlinkClusterSpec}. Requested by {@code number_executors} ≥ {@value #MIN_EXECUTORS} for {@code
 * spark} and, since ADR 0105 (lot H7), for {@code hive} and {@code apachesqoop}; absent or below: a single
 * pod (local mode). Capped at {@value #MAX_EXECUTORS} workers, of the size of {@code executor_instance_type}
 * (failing that, {@code instance_type}). The master, of fixed size, is neither counted nor billed.
 *
 * @param requested the request as written, before the cap (run log)
 */
public record SparkClusterSpec(int executors, String executorInstanceType, int requested) {

    public static final int MIN_EXECUTORS = 2;
    public static final int MAX_EXECUTORS = 16;

    public static Optional<SparkClusterSpec> of(Options options) {
        Integer number;
        String executor;
        if (options instanceof SparkOptions spark) {
            number = spark.getNumberExecutors();
            executor = spark.getExecutorInstanceType();
        } else if (options instanceof HiveOptions hive) {
            number = hive.getNumberExecutors();
            executor = hive.getExecutorInstanceType();
        } else if (options instanceof SqoopOptions sqoop) {
            number = sqoop.getNumberExecutors();
            executor = sqoop.getExecutorInstanceType();
        } else {
            return Optional.empty();
        }
        if (number == null || number < MIN_EXECUTORS) {
            return Optional.empty();
        }
        return Optional.of(new SparkClusterSpec(Math.min(MAX_EXECUTORS, number),
                executor != null ? executor : options.getInstanceType(), number));
    }
}
