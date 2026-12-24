package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.InstanceType;
import graal.systems.system.SparkOptions;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Spark in <strong>local</strong> mode: a single pod, a single JVM process, {@code spark-submit
 * --master local[N]} (decision D1 by Vincent of 2026-09-29, record {@code docs/design/run-orchestrator.md}
 * §3.3, "local mode").
 *
 * <h2>Why no more cluster mode</h2>
 * <p>The old submission {@code --master k8s:// --deploy-mode cluster} asked the pod to create
 * a driver pod and then executor pods itself, with a ServiceAccount {@code <jobId>-sa}, its mounted
 * token and two pod templates. But the {@code graal-scheduler} Role forbids creating SAs and
 * RoleBindings (rule 8 of {@code backend/CLAUDE.md}), the token is no longer mounted
 * ({@code automountServiceAccountToken: false}), and the pod templates did not even render
 * ({@code metrics.yaml.ftl} requires {@code infrastructureOrDevice}, absent from their model — family F of
 * the review of 2026-09-27). No Spark run could succeed.</p>
 *
 * <h2>What the model sets</h2>
 * <ul>
 *   <li>{@code cores}: the cores of the pod's instance ({@code instanceType}, failing that
 *       {@code driverInstanceType}), rounded up, at least 1. Never {@code local[*]}: the JVM
 *       would read the cores of the NODE there, not the container limit (rule 2 of {@code
 *       deploy/CLAUDE.md});</li>
 *   <li>{@code driverMemoryMb}: {@value #HEAP_RATIO} of the instance's memory — the rest goes to
 *       PySpark's Python workers, the metaspace and off-heap memory, without which the pod ends up
 *       {@code OOMKilled} at its limit;</li>
 *   <li>{@code conf}: {@code options.conf} stripped of the keys that a single pod makes pointless or
 *       contradictory ({@link #ignored(String)}), sorted for a stable rendering;</li>
 *   <li>{@code ignoredConf}: the dropped keys, written to the run's log;</li>
 *   <li>{@code reservedConf}: the keys reserved for the platform ({@link #reserved(String)}), dropped
 *       too and named in the log.</li>
 * </ul>
 *
 * <h2>Options of {@link SparkOptions} that became pointless</h2>
 * <p>The REST contract does not change: they are <strong>accepted and ignored</strong>, never
 * refused. {@code numberExecutors} and {@code executorInstanceType} (no Kubernetes executor: the
 * tasks run in the driver's JVM), {@code dockerImage} (the image comes from
 * {@code graal.runtime.images.spark}, {@link RuntimeImageResolver}), and the {@code conf} keys
 * listed by {@link #ignored(String)}. Distributed mode (master, workers, driver in client mode,
 * record §3.3) will come with the run orchestrator.</p>
 */
@Slf4j
final class SparkLocalMode {

    /** The share of the pod's memory given to the driver heap. */
    static final double HEAP_RATIO = 0.6;

    /** Where Spark writes: the only writable path of a read-only rootfs (emptyDir). */
    static final String SCRATCH = "/tmp";

    private static final List<String> IGNORED_PREFIXES = List.of("spark.kubernetes.");

    private static final Set<String> IGNORED_KEYS = Set.of(
            "spark.master",
            "spark.submit.deployMode",
            "spark.executor.instances",
            "spark.driver.host",
            "spark.driver.bindAddress",
            "spark.driver.memory",
            "spark.local.dir",
            "spark.jars.ivy");

    /**
     * Keys that the user's conf NEVER redefines, in local mode as in distributed (and for hive):
     * {@code spark.redaction.regex} masks, in the run's logs (conf displayed by {@code --verbose} and
     * {@code spark.logConf}, UI), the catalog token and {@code spark.authenticate.secret}. The
     * user's conf is applied after the platform's: without this filter, a regex that no longer
     * recognizes "token" would publish the run token in plaintext. Dropped and named in the log.
     */
    private static final Set<String> RESERVED_KEYS = Set.of("spark.redaction.regex");

    /**
     * ADR 0105, lot H9: the configuration of the OpenLineage listener (transport {@code file}, location, namespace)
     * belongs to the platform ({@code lineage.spark.sh.ftl}): a user conf would send it to the network
     * or outside the file that is re-read. Dropped and named in the log.
     */
    private static final List<String> RESERVED_PREFIXES = List.of("spark.openlineage.");

    /**
     * The user's listeners: MERGED with the OpenLineage one into a single {@code --conf}
     * ({@code lineage.spark.sh.ftl}) — a user's {@code --conf spark.extraListeners} would otherwise overwrite that
     * of the properties file.
     */
    static final String EXTRA_LISTENERS = "spark.extraListeners";

    private SparkLocalMode() {
    }

    /** A {@code conf} key reserved for the platform (protection of the run's secrets), never rendered. */
    static boolean reserved(String key) {
        String k = key.strip();
        return RESERVED_KEYS.contains(k) || RESERVED_PREFIXES.stream().anyMatch(k::startsWith);
    }

    /** A {@code conf} key that a local run drops: it would contradict local mode or the pod. */
    static boolean ignored(String key) {
        return IGNORED_KEYS.contains(key) || IGNORED_PREFIXES.stream().anyMatch(key::startsWith);
    }

    /**
     * The {@code sparkLocal} model of {@code spark.run.sh.ftl}. Also sets {@code instanceType} to
     * {@code driverInstanceType} when it is missing: the single pod takes the driver's size.
     */
    static Map<String, Object> model(SparkOptions options, Map<String, InstanceType> instanceTypes) {
        if (options.getInstanceType() == null && options.getDriverInstanceType() != null) {
            options.setInstanceType(options.getDriverInstanceType());
        }
        InstanceType instance = instanceTypes == null || options.getInstanceType() == null
                ? null : instanceTypes.get(options.getInstanceType());

        int cores = instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();
        long driverMemoryMb = Math.max(256, (long) (memoryMb * HEAP_RATIO));

        Map<String, String> conf = new TreeMap<>();
        List<String> ignoredConf = new ArrayList<>();
        List<String> reservedConf = new ArrayList<>();
        StringBuilder listeners = new StringBuilder();
        if (options.getConf() != null) {
            options.getConf().forEach((key, value) -> {
                if (key == null) {
                    return;
                }
                if (EXTRA_LISTENERS.equals(key.strip())) {
                    listeners.append(listeners(value));
                } else if (reserved(key)) {
                    reservedConf.add(key);
                } else if (ignored(key)) {
                    ignoredConf.add(key);
                } else {
                    conf.put(key, value == null ? "" : String.valueOf(value));
                }
            });
        }
        ignoredConf.sort(String::compareTo);
        reservedConf.sort(String::compareTo);
        if (!ignoredConf.isEmpty()) {
            log.info("Local Spark: conf keys ignored {}", ignoredConf);
        }
        if (!reservedConf.isEmpty()) {
            log.info("Spark: conf keys reserved for the platform, ignored {}", reservedConf);
        }
        if (options.getNumberExecutors() != null && options.getNumberExecutors() > 1) {
            log.info("Local Spark: numberExecutors={} ignored, a single pod (local[{}])", options.getNumberExecutors(), cores);
        }

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("cores", cores);
        model.put("driverMemoryMb", driverMemoryMb);
        model.put("scratch", SCRATCH);
        model.put("conf", conf);
        model.put("ignoredConf", ignoredConf);
        model.put("reservedConf", reservedConf);
        model.put("extraListeners", listeners.toString());
        return model;
    }

    /** The listeners of a {@code spark.extraListeners}: comma-separated names, blanks and empties removed. */
    static String listeners(Object value) {
        if (value == null) {
            return "";
        }
        return java.util.Arrays.stream(String.valueOf(value).split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.joining(","));
    }
}
