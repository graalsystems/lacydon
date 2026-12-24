package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DaskOptions;
import graal.systems.system.DbtCommands;
import graal.systems.system.DbtOptions;
import graal.systems.system.FlinkOptions;
import graal.systems.system.InstanceType;
import graal.systems.system.Options;
import graal.systems.system.RayOptions;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * dbt, Dask, Ray and Flink in <strong>local</strong> mode: a single pod, a single container, sized by
 * {@code instanceType} (decision D1, wave v1.1; record {@code docs/design/run-orchestrator.md}
 * §3.6 to §3.8, "local mode"). Same principle as {@link SparkLocalMode}: no pod talks to
 * the apiserver, neither a per-job ServiceAccount, nor CRD, nor {@code KubeCluster} or KubeRay cluster
 * (ADR 0018, rules 8 and 9 of {@code backend/CLAUDE.md}).
 *
 * <h2>What the {@code localRuntime} model sets</h2>
 * <ul>
 *   <li>{@code cpus}: the instance's cores, rounded up, at least 1 — never "all the
 *       cores": Dask and Ray would read those of the NODE, not the container limit;</li>
 *   <li>{@code memoryMb}: the instance's memory, in MiB (the container limit is set in
 *       {@code M} by {@code job.yaml.ftl}: {@code toMegabytes()} is in MiB, the gap works in our
 *       favor);</li>
 *   <li>{@code daskMemoryMb}: {@value #DASK_MEMORY_RATIO} of the memory, the Dask worker's limit.
 *       The nanny pauses it at 80% and kills it at 95% of ITS limit, that is ≈ 86% of the container's:
 *       before the kernel kills the pod (record §3.7);</li>
 *   <li>{@code rayObjectStoreMb}: {@value #RAY_OBJECT_STORE_RATIO} of the memory, Ray's object
 *       store, served by {@code /dev/shm}; {@code shmMb}: the size of this in-memory volume (a bit
 *       more than the store, Ray also puts its locks there);</li>
 *   <li>for dbt: {@code dbtCommands} (the sequence of commands, {@link DbtCommands}) and
 *       {@code dbtProfilesDir} (empty = the project folder);</li>
 *   <li>for Flink (ADR 0044, {@code flink run -t local}: a mini-cluster in the client's JVM):
 *       {@code flinkHeapMb} ({@value #FLINK_HEAP_RATIO} of the memory, the {@code -Xmx} of the client, which
 *       carries JobManager and TaskManager), {@code flinkConf} (the user's {@code conf}, sorted,
 *       without the deployment keys) and {@code flinkIgnoredConf} (the discarded keys, named in the
 *       run log). Slots and parallelism = {@code cpus}.</li>
 * </ul>
 *
 * <p>Options that became pointless, <strong>accepted and ignored</strong> (contract unchanged):
 * {@code numberWorkers}, {@code numberWorkersMax}, {@code driverInstanceType},
 * {@code workerInstanceType} (Dask and Ray), {@code jobManagerInstanceType} (except as fallback),
 * {@code taskManagerInstanceType}, {@code numberTaskManagers} (Flink), {@code dockerImage} (the image comes from
 * {@code graal.runtime.images.<type>}). Distributed mode (scheduler/head + workers + driver, records
 * §3.7 and §3.8) will come with the run orchestrator.</p>
 */
@Slf4j
final class LocalRuntimeMode {

    static final double DASK_MEMORY_RATIO = 0.9;
    static final double RAY_OBJECT_STORE_RATIO = 0.3;
    /** The minimum Ray accepts for its object store (75 MiB, {@code ray_constants}). */
    static final long RAY_OBJECT_STORE_MIN_MB = 80;
    static final long SHM_MARGIN_MB = 64;
    /** The share of the pod memory given to the Flink client's heap (the rest: metaspace, network, off-heap). */
    static final double FLINK_HEAP_RATIO = 0.7;

    /**
     * The Flink {@code conf} keys that a local run discards: they would choose another deployment
     * (native Kubernetes, remote cluster, high availability) or contradict the pod size.
     */
    private static final Set<String> FLINK_IGNORED_KEYS = Set.of(
            "execution.target",
            "taskmanager.numberOfTaskSlots",
            "parallelism.default");
    private static final List<String> FLINK_IGNORED_PREFIXES = List.of(
            "kubernetes.",
            "jobmanager.rpc.",
            "high-availability");

    private LocalRuntimeMode() {
    }

    /** The {@code localRuntime} model of the {@code dbt}, {@code dask} and {@code ray} templates. */
    static Map<String, Object> model(Options options, Map<String, InstanceType> instanceTypes) {
        if (options.getInstanceType() == null) {
            String fallback = options instanceof DaskOptions dask ? dask.getDriverInstanceType()
                    : options instanceof RayOptions ray ? ray.getDriverInstanceType()
                    : options instanceof FlinkOptions flink ? flink.getJobManagerInstanceType() : null;
            if (fallback != null) {
                options.setInstanceType(fallback);
            }
        }
        InstanceType instance = instanceTypes == null || options.getInstanceType() == null
                ? null : instanceTypes.get(options.getInstanceType());
        int cpus = instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("cpus", cpus);
        model.put("memoryMb", memoryMb);
        if (options instanceof DaskOptions dask) {
            model.put("daskMemoryMb", Math.max(256, (long) (memoryMb * DASK_MEMORY_RATIO)));
            if (dask.getNumberWorkers() != null && dask.getNumberWorkers() > 1) {
                log.info("Local Dask: numberWorkers={} ignored, a single pod (1 worker, {} thread(s))", dask.getNumberWorkers(), cpus);
            }
        } else if (options instanceof RayOptions ray) {
            long objectStore = Math.max(RAY_OBJECT_STORE_MIN_MB, (long) (memoryMb * RAY_OBJECT_STORE_RATIO));
            model.put("rayObjectStoreMb", objectStore);
            model.put("shmMb", objectStore + SHM_MARGIN_MB);
            if (ray.getNumberWorkers() != null && ray.getNumberWorkers() > 1) {
                log.info("Local Ray: numberWorkers={} ignored, a single pod ({} CPU)", ray.getNumberWorkers(), cpus);
            }
        } else if (options instanceof FlinkOptions flink) {
            model.put("flinkHeapMb", Math.max(256, (long) (memoryMb * FLINK_HEAP_RATIO)));
            Map<String, String> conf = new TreeMap<>();
            List<String> ignoredConf = new ArrayList<>();
            if (flink.getConf() != null) {
                flink.getConf().forEach((key, value) -> {
                    if (key == null) {
                        return;
                    }
                    if (flinkIgnored(key)) {
                        ignoredConf.add(key);
                    } else {
                        conf.put(key, value == null ? "" : value);
                    }
                });
            }
            ignoredConf.sort(String::compareTo);
            if (!ignoredConf.isEmpty()) {
                log.info("Local Flink: conf keys ignored {}", ignoredConf);
            }
            model.put("flinkConf", conf);
            model.put("flinkIgnoredConf", ignoredConf);
        } else if (options instanceof DbtOptions dbt) {
            model.put("dbtCommands", DbtCommands.parse(dbt.getCommand()));
            model.put("dbtProfilesDir", profilesDir(dbt.getProfile()));
            model.put("dbtProjectDir", dbt.getProjectDir() == null ? "" : dbt.getProjectDir().trim());
            // ADR 0118: project pulled from git. Paths are relative to the repository (profile included); "." = the root.
            model.put("dbtGit", dbt.getRepository() != null);
        }
        return model;
    }

    /** A Flink {@code conf} key that a local run discards. */
    static boolean flinkIgnored(String key) {
        return FLINK_IGNORED_KEYS.contains(key) || FLINK_IGNORED_PREFIXES.stream().anyMatch(key::startsWith);
    }

    /**
     * The folder of {@code profiles.yml}. Empty, or the old default {@code /root/.dbt} (a path of
     * the legacy image, which ran as root): the project folder. Relative: relative to the project.
     */
    static String profilesDir(String profile) {
        if (StringUtils.isBlank(profile) || profile.trim().startsWith("/root")) {
            return "";
        }
        return profile.trim();
    }
}
