package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.InstanceType;
import graal.systems.system.SparkOptions;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * DISTRIBUTED Spark (2026-10-10, register F4.1, ADR 0018 and record {@code docs/design/run-orchestrator.md}
 * §3.3): a <em>standalone</em> Spark master and workers created by graal-api for the run, the driver
 * in CLIENT mode in the pod of the run's Job. No operator, no CRD, no pod created by a pod:
 * only standard objects that the {@code graal-scheduler} Role grants (Job, Service).
 *
 * <p>Chosen when {@code numberExecutors} ≥ {@value #MIN_EXECUTORS}; otherwise local mode
 * ({@link SparkLocalMode}). The objects, owned by the driver's Job (the GC deletes them with it):
 * <ul>
 *   <li>a headless Service {@code r-<key>} ({@code publishNotReadyAddresses}) that gives the master its
 *   DNS name {@code master.r-<key>.<namespace>.svc.cluster.local};</li>
 *   <li>the Job {@code <key>-master} (1 pod, {@code hostname: master}), fixed size;</li>
 *   <li>the indexed Job {@code <key>-worker} ({@code numberExecutors} pods), at the size of
 *   {@code executorInstanceType} (failing that {@code instanceType}); each worker hosts ONE executor;</li>
 * </ul>
 * The driver ({@code spark-submit --master spark://master… --deploy-mode client}) waits for the master,
 * then runs at the size of {@code instanceType} (failing that {@code driverInstanceType}). End of the run =
 * end of the driver; master and workers are then deleted ({@code RunEventWatcher}). A worker or the
 * master failing fails the run.
 *
 * <p><b>Authentication.</b> {@code spark.authenticate=true} everywhere, secret drawn at random PER RUN,
 * carried by the run's Secret ({@code <key>-run-credentials}, ADR 0025) under {@value #AUTH_SECRET_KEY} and
 * read through {@code secretKeyRef} into the {@code _SPARK_AUTH_SECRET} variable that Spark reads in the
 * absence of {@code spark.authenticate.secret} (never on the command line); the worker passes it on to its
 * executors. The run's NetworkPolicy (ADR 0019) only admits the run's pods; the secret covers the case where
 * the platform's base policy opens intra-namespace traffic. Decision: ADR 0047.
 */
@Slf4j
final class SparkDistributedMode {

    static final int MIN_EXECUTORS = graal.systems.system.SparkClusterSpec.MIN_EXECUTORS;
    /** Cap on a run's workers: beyond it, the request is reduced (run log). */
    static final int MAX_EXECUTORS = graal.systems.system.SparkClusterSpec.MAX_EXECUTORS;
    static final String AUTH_SECRET_KEY = "SPARK_AUTH_SECRET";
    static final int MASTER_PORT = 7077;
    static final int MASTER_UI_PORT = 8080;
    static final int DRIVER_PORT = 7078;
    static final int BLOCK_MANAGER_PORT = 7079;
    /** Memory of the worker daemon (its JVM, not the executor). */
    static final long WORKER_DAEMON_MB = 256;

    static final java.util.Set<String> RESERVED = new java.util.TreeSet<>(java.util.Set.of(
            "spark.authenticate", "spark.authenticate.secret", "spark.network.crypto.enabled",
            "spark.driver.port", "spark.blockManager.port", "spark.executor.cores", "spark.executor.memory",
            "spark.cores.max", "spark.scheduler.minRegisteredResourcesRatio", "spark.scheduler.maxRegisteredResourcesWaitingTime"));

    private SparkDistributedMode() {
    }

    /** True if the options ask for distributed mode. */
    static boolean requested(SparkOptions options) {
        return options != null && options.getNumberExecutors() != null && options.getNumberExecutors() >= MIN_EXECUTORS;
    }

    /** The name of the run's headless Service: a DNS-1035 label (a letter first). */
    static String serviceName(String key) {
        return "r-" + key;
    }

    /** The full DNS name of the master. */
    static String masterHost(String key, String namespace) {
        return "master." + serviceName(key) + "." + namespace + ".svc.cluster.local";
    }

    /**
     * The {@code sparkDistributed} model of {@code spark.run.sh.ftl} and {@code spark.distributed.yaml.ftl},
     * empty if distributed mode is not requested.
     */
    static Optional<Map<String, Object>> model(graal.systems.system.Options options, Map<String, InstanceType> instanceTypes,
                                               String key, String namespace) {
        // Spark, and since ADR 0105 (lot H7) hive and apachesqoop: the SAME spec as quotas and billing.
        Optional<graal.systems.system.SparkClusterSpec> spec = graal.systems.system.SparkClusterSpec.of(options);
        if (spec.isEmpty()) {
            return Optional.empty();
        }
        int workers = spec.get().executors();
        if (workers < spec.get().requested()) {
            log.info("Distributed Spark: numberExecutors={} reduced to {}", spec.get().requested(), workers);
        }
        String executorType = spec.get().executorInstanceType();
        InstanceType executor = instanceTypes == null || executorType == null ? null : instanceTypes.get(executorType);
        int cores = executor == null ? 1 : Math.max(1, (int) Math.ceil(executor.getCpus()));
        long workerMemoryMb = executor == null || executor.getMemory() == null ? 1024 : executor.getMemory().toMegabytes();
        // The container carries the worker's JVM AND the executor's: executor heap at 55% of the
        // limit, the rest to the daemon, the off-heap overhead and PySpark's Python workers.
        long executorMemoryMb = Math.max(384, workerMemoryMb * 55 / 100);
        long offeredMemoryMb = executorMemoryMb + 64;

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("workers", workers);
        model.put("executorInstanceType", executorType);
        model.put("workerCores", cores);
        model.put("workerMemoryMb", workerMemoryMb);
        model.put("workerOfferedMemoryMb", offeredMemoryMb);
        model.put("workerDaemonMb", WORKER_DAEMON_MB);
        model.put("executorMemoryMb", executorMemoryMb);
        model.put("coresMax", workers * cores);
        model.put("service", serviceName(key));
        model.put("masterHost", masterHost(key, namespace));
        model.put("masterUrl", "spark://" + masterHost(key, namespace) + ":" + MASTER_PORT);
        model.put("masterPort", MASTER_PORT);
        model.put("masterUiPort", MASTER_UI_PORT);
        model.put("driverPort", DRIVER_PORT);
        model.put("blockManagerPort", BLOCK_MANAGER_PORT);
        model.put("authSecretKey", AUTH_SECRET_KEY);
        // Keys set by distributed mode: those of options.conf that would contradict them are dropped.
        model.put("reserved", java.util.List.copyOf(RESERVED));
        return Optional.of(model);
    }
}
