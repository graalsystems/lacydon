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

/**
 * What a run RESERVES on the cluster, in thousandths of vCPU and in MiB (SEC-12, 2026-10-06): the sum
 * of the pods that the scheduler creates for it, each sized by its instance type (requests =
 * limits in the templates, {@code pod.yaml.ftl}).
 *
 * <ul>
 *   <li>every run: the pod of {@code instanceType} (Spark, Dask, Ray, dbt — D1 — and Flink — ADR 0044 —
 *       run in LOCAL mode, a single pod; failing {@code instanceType}, the instance of the driver or
 *       of the JobManager, like {@code SparkLocalMode} and {@code LocalRuntimeMode});</li>
 *   <li>Flink on a standalone cluster, Beam on FlinkRunner ({@link FlinkClusterSpec}): + the JobManager
 *       + {@code taskManagers} TaskManagers of the run;</li>
 *   <li>TensorFlow: + replicas × {@code numberReplicas}; PyTorch, XGBoost: + master + workers ×
 *       {@code numberReplicas}; MXNet: + scheduler + server + workers × {@code numberReplicas}.</li>
 * </ul>
 *
 * <p>An instance type absent from the catalog counts as the {@code LocalRuntimeMode} fallback: 1 vCPU,
 * 1 GiB. The platform's init containers and sidecars are not counted.</p>
 */
public record RunFootprint(long milliCpus, long memoryMb) {

    static final long FALLBACK_MILLI_CPUS = 1000;
    static final long FALLBACK_MEMORY_MB = 1024;

    public static final RunFootprint ZERO = new RunFootprint(0, 0);

    public RunFootprint plus(RunFootprint other) {
        return new RunFootprint(this.milliCpus + other.milliCpus, this.memoryMb + other.memoryMb);
    }

    public static RunFootprint of(Job job, Map<String, InstanceType> instanceTypes) {
        if (job == null || job.getOptions() == null) {
            return ZERO;
        }
        Options options = job.getOptions();
        if (options instanceof SqlOptions) {
            // F3.3 (lot L05): a SQL job occupies no pod in the namespace.
            return ZERO;
        }
        if (DistributedTraining.isDistributed(options)) {
            return distributed(options, instanceTypes);
        }
        RunFootprint total = pod(mainInstanceType(options), instanceTypes, 1);
        // Standalone Flink (ADR 0044) and Beam on FlinkRunner: + JobManager + TaskManagers of the run.
        java.util.Optional<FlinkClusterSpec> flinkCluster;
        try {
            flinkCluster = FlinkClusterSpec.of(options);
        } catch (IllegalArgumentException e) {
            flinkCluster = java.util.Optional.empty();
        }
        if (flinkCluster.isPresent()) {
            FlinkClusterSpec spec = flinkCluster.get();
            total = total.plus(pod(spec.jobManagerInstanceType(), instanceTypes, 1))
                    .plus(pod(spec.taskManagerInstanceType(), instanceTypes, spec.taskManagers()));
        }
        // Distributed Spark (ADR 0047; hive and apachesqoop since ADR 0105, lot H7): + the run's workers, as billing
        // counts them (the master, of fixed size, is not). Before 2026-11-01, only the driver counted.
        java.util.Optional<SparkClusterSpec> sparkCluster = SparkClusterSpec.of(options);
        if (sparkCluster.isPresent()) {
            total = total.plus(pod(sparkCluster.get().executorInstanceType(), instanceTypes, sparkCluster.get().executors()));
        }
        return total;
    }

    /**
     * A distributed training (ADR 0048): ONE indexed Job of {@code pods} pods, all of the size of the
     * members ({@link DistributedTraining}). That is what runs; the "main" pod does not exist
     * separately. An out-of-bounds number of members (refused at creation) counts as one pod.
     */
    private static RunFootprint distributed(Options options, Map<String, InstanceType> instanceTypes) {
        try {
            DistributedTraining training = DistributedTraining.of(options).orElseThrow();
            String type = training.instanceType() != null ? training.instanceType() : options.getInstanceType();
            return pod(type, instanceTypes, training.pods());
        } catch (IllegalArgumentException e) {
            return pod(options.getInstanceType(), instanceTypes, 1);
        }
    }

    /**
     * A pod of an instance type: a workspace ({@code workspace.deployment.yaml.ftl}, one
     * replica, requests = limits of {@code instanceType}). Unknown or absent type: the fallback.
     */
    public static RunFootprint ofInstanceType(String instanceTypeId, Map<String, InstanceType> instanceTypes) {
        return pod(instanceTypeId, instanceTypes, 1);
    }

    /**
     * The pods of a MANAGED warehouse (ADR 0100 §4), counted like a running workspace: a postgresql, mysql or
     * mariadb database = one pod of its {@code instance_type}; a dedicated Trino or a Starburst = the coordinator
     * and its
     * workers, each of its type. Another warehouse (external, schema of the platform's Trino): nothing.
     */
    public static RunFootprint ofDataWarehouse(DataWarehouse dataWarehouse, Map<String, InstanceType> instanceTypes) {
        if (dataWarehouse == null || !"managed".equals(dataWarehouse.getType())) {
            return ZERO;
        }
        DataWarehouseOptions options = dataWarehouse.getOptions();
        if (options instanceof PostgreSQLOptions || options instanceof MySQLOptions || options instanceof MariaDBOptions) {
            return pod(((ExternalDataWarehouseOptions) options).getInstanceType(), instanceTypes, 1);
        }
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            ManagedDataWarehouseOptions managed = (ManagedDataWarehouseOptions) options;
            String coordinator = managed instanceof TrinoOptions t ? t.getCoordinatorInstanceType() : ((StarburstOptions) managed).getCoordinatorInstanceType();
            String worker = managed instanceof TrinoOptions t ? t.getWorkerInstanceType() : ((StarburstOptions) managed).getWorkerInstanceType();
            Integer workers = managed instanceof TrinoOptions t ? t.getNumberWorkers() : ((StarburstOptions) managed).getNumberWorkers();
            String coordinatorType = coordinator == null || coordinator.isBlank() ? managed.getInstanceType() : coordinator;
            String workerType = worker == null || worker.isBlank() ? coordinatorType : worker;
            return pod(coordinatorType, instanceTypes, 1).plus(pod(workerType, instanceTypes, workers == null ? 0 : workers));
        }
        return ZERO;
    }

    /**
     * The pods of a MANAGED store (ADR 0120 §3): {@code replication.replicas} pods of its {@code instance_type} — each
     * replica counts. A stopped store is not counted (the caller does not pass it).
     */
    public static RunFootprint ofDataStore(DataStore dataStore, Map<String, InstanceType> instanceTypes) {
        if (dataStore == null) {
            return ZERO;
        }
        return pod(dataStore.getInstanceType(), instanceTypes, dataStore.wantedReplicas());
    }

    /** {@link #ofDataStore} for {@code replicas} replicas (the delta of a scale-up). */
    public static RunFootprint ofDataStore(DataStore dataStore, Map<String, InstanceType> instanceTypes, int replicas) {
        if (dataStore == null) {
            return ZERO;
        }
        return pod(dataStore.getInstanceType(), instanceTypes, replicas);
    }

    private static String mainInstanceType(Options options) {
        if (StringUtils.isNotBlank(options.getInstanceType())) {
            return options.getInstanceType();
        }
        if (options instanceof SparkOptions spark) {
            return spark.getDriverInstanceType();
        }
        if (options instanceof DaskOptions dask) {
            return dask.getDriverInstanceType();
        }
        if (options instanceof RayOptions ray) {
            return ray.getDriverInstanceType();
        }
        if (options instanceof FlinkOptions flink) {
            return flink.getJobManagerInstanceType();
        }
        return null;
    }

    /** The main pod always exists: without a known instance type, it counts as the fallback. */
    private static RunFootprint pod(String instanceTypeId, Map<String, InstanceType> instanceTypes, int count) {
        if (count <= 0) {
            return ZERO;
        }
        InstanceType instance = instanceTypeId == null || instanceTypes == null ? null : instanceTypes.get(instanceTypeId);
        long milli = instance == null ? FALLBACK_MILLI_CPUS : (long) Math.ceil(instance.getCpus() * 1000);
        long memory = instance == null || instance.getMemory() == null ? FALLBACK_MEMORY_MB : instance.getMemory().toMegabytes();
        return new RunFootprint(milli * count, memory * count);
    }
}
