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
 * Ce qu'un run RÉSERVE sur le cluster, en millièmes de vCPU et en Mio (SEC-12, 2026-10-06) : la somme
 * des pods que l'ordonnanceur crée pour lui, chacun dimensionné par son type d'instance (requests =
 * limits dans les gabarits, {@code pod.yaml.ftl}).
 *
 * <ul>
 *   <li>tout run : le pod de {@code instanceType} (Spark, Dask, Ray, dbt — D1 — et Flink — ADR 0044 —
 *       tournent en mode LOCAL, un seul pod ; à défaut d'{@code instanceType}, l'instance du driver ou
 *       du JobManager, comme {@code SparkLocalMode} et {@code LocalRuntimeMode}) ;</li>
 *   <li>Flink en cluster standalone, Beam sur FlinkRunner ({@link FlinkClusterSpec}) : + le JobManager
 *       + {@code taskManagers} TaskManagers du run ;</li>
 *   <li>TensorFlow : + réplicas × {@code numberReplicas} ; PyTorch, XGBoost : + master + workers ×
 *       {@code numberReplicas} ; MXNet : + scheduler + server + workers × {@code numberReplicas}.</li>
 * </ul>
 *
 * <p>Un type d'instance absent du catalogue compte comme le repli de {@code LocalRuntimeMode} : 1 vCPU,
 * 1 Gio. Les init-containers et sidecars de la plateforme ne sont pas comptés.</p>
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
            // F3.3 (lot L05) : un job SQL n'occupe aucun pod du namespace.
            return ZERO;
        }
        if (DistributedTraining.isDistributed(options)) {
            return distributed(options, instanceTypes);
        }
        RunFootprint total = pod(mainInstanceType(options), instanceTypes, 1);
        // Flink standalone (ADR 0044) et Beam sur FlinkRunner : + JobManager + TaskManagers du run.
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
        // Spark distribué (ADR 0047 ; hive et apachesqoop depuis l'ADR 0105, lot H7) : + les workers du run, comme la
        // facturation les compte (le master, de taille fixe, ne l'est pas). Avant le 2026-11-01, seul le driver comptait.
        java.util.Optional<SparkClusterSpec> sparkCluster = SparkClusterSpec.of(options);
        if (sparkCluster.isPresent()) {
            total = total.plus(pod(sparkCluster.get().executorInstanceType(), instanceTypes, sparkCluster.get().executors()));
        }
        return total;
    }

    /**
     * Un entraînement distribué (ADR 0048) : UN Job indexé de {@code pods} pods, tous de la taille des
     * membres ({@link DistributedTraining}). C'est ce qui tourne ; le pod « principal » n'existe pas à
     * part. Un nombre de membres hors bornes (refusé à la création) compte comme un pod.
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
     * Un pod d'un type d'instance : un espace de travail ({@code workspace.deployment.yaml.ftl}, une
     * réplique, requests = limits de {@code instanceType}). Type inconnu ou absent : le repli.
     */
    public static RunFootprint ofInstanceType(String instanceTypeId, Map<String, InstanceType> instanceTypes) {
        return pod(instanceTypeId, instanceTypes, 1);
    }

    /**
     * Les pods d'un entrepôt GÉRÉ (ADR 0100 §4), comptés comme un espace en marche : une base postgresql, mysql ou
     * mariadb = un pod de son {@code instance_type} ; un Trino dédié ou un Starburst = le coordinateur et ses workers,
     * chacun de son type. Un autre entrepôt (externe, schéma du Trino de la plateforme) : rien.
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
     * Les pods d'un magasin GÉRÉ (ADR 0120 §3) : {@code replication.replicas} pods de son {@code instance_type} — chaque
     * réplique compte. Un magasin arrêté n'est pas compté (l'appelant ne le passe pas).
     */
    public static RunFootprint ofDataStore(DataStore dataStore, Map<String, InstanceType> instanceTypes) {
        if (dataStore == null) {
            return ZERO;
        }
        return pod(dataStore.getInstanceType(), instanceTypes, dataStore.wantedReplicas());
    }

    /** {@link #ofDataStore} pour {@code replicas} réplicas (l'écart d'une montée d'échelle). */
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

    /** Le pod principal existe toujours : sans type d'instance connu, il compte pour le repli. */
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
