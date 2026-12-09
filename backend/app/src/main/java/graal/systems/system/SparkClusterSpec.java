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
 * Le cluster Spark standalone d'un run (ADR 0047) : le SEUL calcul, lu par l'ordonnanceur
 * ({@code SparkDistributedMode}), les quotas ({@link RunFootprint}) et la facturation ({@code EventManager}), sur le
 * modèle de {@link FlinkClusterSpec}. Demandé par {@code number_executors} ≥ {@value #MIN_EXECUTORS} pour {@code spark}
 * et, depuis l'ADR 0105 (lot H7), pour {@code hive} et {@code apachesqoop} ; absent ou en dessous : un seul pod (mode
 * local). Plafonné à {@value #MAX_EXECUTORS} workers, de la taille de {@code executor_instance_type} (à défaut
 * {@code instance_type}). Le master, de taille fixe, n'est ni compté ni facturé.
 *
 * @param requested la demande telle qu'écrite, avant plafond (journal du run)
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
