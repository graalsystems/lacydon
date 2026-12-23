package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.BeamOptions;
import graal.systems.system.FlinkClusterSpec;
import graal.systems.system.HiveOptions;
import graal.systems.system.InstanceType;
import graal.systems.system.JvmOptions;
import graal.systems.system.Options;
import graal.systems.system.PulsarJobOptions;
import graal.systems.system.SpringCloudDataFlowOptions;
import graal.systems.system.SqoopCommand;
import graal.systems.system.SqoopOptions;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The {@code jvmRuntime} model of the JVM, stream and Hadoop types of register §0 (lot L04, 2026-10-10):
 * {@code jvm.run.sh.ftl} (spring-batch, spring-cloud-data-flow, akka-data-pipeline, beam),
 * {@code hadoop.jar.run.sh.ftl} (apachehadoop, apachemapreduce), {@code pulsar.run.sh.ftl},
 * {@code sqoop.run.sh.ftl} and {@code hive.run.sh.ftl}. A single pod, sized by
 * {@code instanceType} like {@link LocalRuntimeMode} — except Beam on FlinkRunner, whose cluster
 * is {@link RunFlinkCluster}.
 *
 * <ul>
 *   <li>{@code cpus}, {@code memoryMb}: the pod's instance (never the node's cores);</li>
 *   <li>{@code heapMb}: {@value #HEAP_RATIO} of the memory, the program's {@code -Xmx};</li>
 *   <li>{@code properties}: the user's {@code -D}, sorted; each an inert word at rendering;</li>
 *   <li>Beam: {@code runner} ({@code DirectRunner} or {@code FlinkRunner}), {@code flinkMaster},
 *       {@code parallelism};</li>
 *   <li>Pulsar: {@code brokerHeapMb}, {@code brokerDirectMb}, {@code clientHeapMb} (the broker and the
 *       program share the pod), {@code topics} as full URLs;</li>
 *   <li>Sqoop (Spark JDBC facade, ADR 0045): {@code sqoopWords} ({@link SqoopCommand}),
 *       {@code passwordEnv}, {@code driverMemoryMb};</li>
 *   <li>Hive: {@code cores}, {@code driverMemoryMb} ({@link SparkLocalMode#HEAP_RATIO}), {@code conf}
 *       filtered by {@link SparkLocalMode#ignored} and {@link SparkLocalMode#reserved}, {@code ignoredConf},
 *       {@code reservedConf}.</li>
 * </ul>
 */
@Slf4j
final class JvmRuntimeMode {

    static final String MODEL = "jvmRuntime";
    static final double HEAP_RATIO = 0.7;
    static final double PULSAR_BROKER_HEAP_RATIO = 0.35;
    static final double PULSAR_BROKER_DIRECT_RATIO = 0.2;
    static final double PULSAR_CLIENT_HEAP_RATIO = 0.25;

    private JvmRuntimeMode() {
    }

    static Map<String, Object> model(String key, Options options, Map<String, InstanceType> instanceTypes) {
        InstanceType instance = instanceTypes == null || options.getInstanceType() == null
                ? null : instanceTypes.get(options.getInstanceType());
        int cpus = instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("cpus", cpus);
        model.put("memoryMb", memoryMb);
        model.put("heapMb", Math.max(256, (long) (memoryMb * HEAP_RATIO)));
        Map<String, String> properties = new TreeMap<>();
        if (options instanceof JvmOptions jvm) {
            if (jvm.getProperties() != null) {
                jvm.getProperties().forEach((k, v) -> {
                    if (StringUtils.isNotBlank(k)) {
                        properties.put(k.trim(), v == null ? "" : v);
                    }
                });
            }
            model.put("mainClass", StringUtils.trimToEmpty(jvm.getMainClassName()));
        }
        if (options instanceof SpringCloudDataFlowOptions scdf && StringUtils.isNotBlank(scdf.getTaskName())) {
            properties.putIfAbsent("spring.cloud.task.name", scdf.getTaskName().trim());
        }
        model.put("properties", properties);

        if (options instanceof BeamOptions beam) {
            FlinkClusterSpec.of(beam).ifPresentOrElse(spec -> {
                model.put("runner", "FlinkRunner");
                model.put("flinkMaster", RunFlinkCluster.restAddress(key));
                int slots = instanceTypes == null || instanceTypes.get(spec.taskManagerInstanceType()) == null ? 1
                        : Math.max(1, (int) Math.ceil(instanceTypes.get(spec.taskManagerInstanceType()).getCpus()));
                model.put("parallelism", slots * spec.taskManagers());
                model.put("taskManagers", spec.taskManagers());
            }, () -> {
                model.put("runner", "DirectRunner");
                model.put("parallelism", cpus);
            });
        } else if (options instanceof PulsarJobOptions pulsar) {
            model.put("brokerHeapMb", Math.max(256, (long) (memoryMb * PULSAR_BROKER_HEAP_RATIO)));
            model.put("brokerDirectMb", Math.max(256, (long) (memoryMb * PULSAR_BROKER_DIRECT_RATIO)));
            model.put("clientHeapMb", Math.max(128, (long) (memoryMb * PULSAR_CLIENT_HEAP_RATIO)));
            model.put("topics", PulsarJobOptions.normalizedTopics(pulsar.getTopics()));
        } else if (options instanceof SqoopOptions sqoop) {
            model.put("sqoopWords", SqoopCommand.parse(sqoop.getCommand()));
            String passwordEnv = StringUtils.trimToEmpty(sqoop.getPasswordEnv());
            // Rendered as is in `${NAME+x}` of the script: a shell identifier, otherwise nothing starts (400 at creation).
            if (!passwordEnv.isEmpty() && !passwordEnv.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException("password_env: a secret name of the job is expected, got '" + passwordEnv + "'");
            }
            model.put("passwordEnv", passwordEnv);
            model.put("driverMemoryMb", sparkDriverMemoryMb(memoryMb, options.getInstanceType()));
        } else if (options instanceof graal.systems.system.KafkaMirrorOptions) {
            // ADR 0105, H10: MirrorMaker 2 only needs the heap (heapMb), set above.
            model.put("cores", cpus);
        } else if (options instanceof graal.systems.system.IcebergMigrationOptions
                || options instanceof graal.systems.system.CompareOptions) {
            // ADR 0105, H4 and H8: local spark-submit, same cores and driver memory as hive.
            model.put("cores", cpus);
            model.put("driverMemoryMb", sparkDriverMemoryMb(memoryMb, options.getInstanceType()));
        } else if (options instanceof HiveOptions hive) {
            model.put("cores", cpus);
            model.put("driverMemoryMb", sparkDriverMemoryMb(memoryMb, options.getInstanceType()));
            Map<String, String> conf = new TreeMap<>();
            List<String> ignoredConf = new ArrayList<>();
            List<String> reservedConf = new ArrayList<>();
            StringBuilder listeners = new StringBuilder();
            if (hive.getConf() != null) {
                hive.getConf().forEach((k, v) -> {
                    if (k == null) {
                        return;
                    }
                    if (SparkLocalMode.EXTRA_LISTENERS.equals(k.strip())) {
                        listeners.append(SparkLocalMode.listeners(v));
                    } else if (SparkLocalMode.reserved(k)) {
                        reservedConf.add(k);
                    } else if (SparkLocalMode.ignored(k)) {
                        ignoredConf.add(k);
                    } else {
                        conf.put(k, v == null ? "" : v);
                    }
                });
            }
            ignoredConf.sort(String::compareTo);
            reservedConf.sort(String::compareTo);
            model.put("conf", conf);
            model.put("ignoredConf", ignoredConf);
            model.put("reservedConf", reservedConf);
            model.put("extraListeners", listeners.toString());
        }
        return model;
    }

    /**
     * The heap of the Spark driver (Sqoop facade, Hive): {@link SparkLocalMode#HEAP_RATIO} of the instance. Spark
     * refuses to start under ~450 MiB of system memory ("INVALID_DRIVER_MEMORY … must be at least 471859200"): an
     * instance that is too small is refused HERE (400 at launch, with the type named) rather than a run that
     * fails at startup (measured on dev on 2026-10-24: Sqoop on Standard_Development_D0_v1, driver 307m, run
     * failed).
     */
    static long sparkDriverMemoryMb(long memoryMb, String instanceType) {
        long driverMemoryMb = (long) (memoryMb * SparkLocalMode.HEAP_RATIO);
        if (driverMemoryMb < SPARK_MIN_DRIVER_MB) {
            throw new IllegalArgumentException("instance type " + instanceType + " (" + memoryMb + " MiB) is too small "
                    + "for Spark: at least " + SPARK_MIN_DRIVER_MB + " MiB of heap, i.e. an instance of at least "
                    + (long) Math.ceil(SPARK_MIN_DRIVER_MB / SparkLocalMode.HEAP_RATIO) + " MiB");
        }
        return driverMemoryMb;
    }

    /** The smallest heap with which the Spark driver starts (450 MiB of system memory required, plus the JVM margin). */
    static final long SPARK_MIN_DRIVER_MB = 512;
}
