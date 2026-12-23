package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.FlinkClusterSpec;
import graal.systems.system.InstanceType;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The STANDALONE Flink cluster of a run (ADR 0044, second step): a JobManager (Deployment
 * {@code fjm-<key>} and its Service), {@code n} TaskManagers (Deployment {@code ftm-<key>}), and the
 * ConfigMap of their scripts. The run's pod (the Job) submits: {@code flink run -m fjm-<key>:8081}
 * for a {@code flink} job, the Beam driver ({@code --flinkMaster}) for a {@code beam} job.
 *
 * <h2>Why this way</h2>
 * <ul>
 *   <li><strong>No CRD, no operator, no SA</strong> (ADR 0018): only verbs that the
 *       {@code graal-scheduler} Role already grants ({@code create}/{@code delete} of deployments, services,
 *       configmaps). Flink's native Kubernetes mode, which creates its pods through the apiserver, is excluded
 *       (rule 8);</li>
 *   <li><strong>owned by the run's Job</strong>: the Deployments and the Service carry an
 *       {@code ownerReference} to it — created AFTER it, like the run's NetworkPolicy — and the
 *       garbage collector deletes them with it. {@code RunEventWatcher} deletes them as soon as the run ends,
 *       without waiting for the Job's TTL ({@code ttlSecondsAfterFinished}, 1 h);</li>
 *   <li><strong>isolated</strong>: the pods carry {@code graal.systems/run-id}; the run's NetworkPolicy
 *       (ADR 0019) covers them — only the run reaches them, and they only reach what the run reaches.</li>
 * </ul>
 *
 * <p>Sizes: {@code jobmanager.memory.process.size} and {@code taskmanager.memory.process.size} =
 * {@value #PROCESS_RATIO} of the memory of their instance (the container limit); slots of a
 * TaskManager = its cores; default parallelism = slots × TaskManagers.</p>
 */
@Slf4j
final class RunFlinkCluster {

    static final String MODEL = "flinkCluster";
    static final int RPC_PORT = 6123;
    static final int BLOB_PORT = 6124;
    static final int REST_PORT = 8081;
    static final double PROCESS_RATIO = 0.9;
    /** The minimum that Flink accepts without failing when computing its memory. */
    static final long MIN_PROCESS_MB = 768;

    /** The keys that the cluster sets itself: removed from the user's {@code conf}. */
    static final Set<String> CLUSTER_KEYS = Set.of("blob.server.port", "rest.port", "rest.address",
            "rest.bind-port", "rest.bind-address", "jobmanager.memory.process.size",
            "taskmanager.memory.process.size", "taskmanager.host", "io.tmp.dirs", "web.submit.enable");

    private RunFlinkCluster() {
    }

    static String serviceName(String key) {
        return "fjm-" + key;
    }

    static String taskManagerName(String key) {
        return "ftm-" + key;
    }

    /** The REST address of the JobManager, the one the client and the Beam driver target. */
    static String restAddress(String key) {
        return serviceName(key) + ":" + REST_PORT;
    }

    static boolean clusterKey(String key) {
        return CLUSTER_KEYS.contains(key) || LocalRuntimeMode.flinkIgnored(key);
    }

    /** The {@value #MODEL} model of the {@code flink.*} templates: JobManager and TaskManagers on the SAME image. */
    static Map<String, Object> model(String key, FlinkClusterSpec spec, Map<String, InstanceType> instanceTypes,
                                     Map<String, String> userConf, String image) {
        return model(key, spec, instanceTypes, userConf, image, image, PROCESS_RATIO);
    }

    /**
     * Python Beam on FlinkRunner (§3.22, 2026-11-09): the JobManager on {@code image} ({@code flink}), the
     * TaskManagers on {@code taskManagerImage} ({@code flink-beam}, Python SDK harness), of whose memory
     * Flink only takes {@value #PYTHON_TASK_MANAGER_PROCESS_RATIO} of the container limit: the {@code boot}
     * harnesses (PROCESS mode) are Python processes OUTSIDE the JVM, in the same container, which
     * {@code taskmanager.memory.process.size} does not count.
     */
    static Map<String, Object> pythonModel(String key, FlinkClusterSpec spec, Map<String, InstanceType> instanceTypes,
                                           String image, String taskManagerImage) {
        return model(key, spec, instanceTypes, Map.of(), image, taskManagerImage, PYTHON_TASK_MANAGER_PROCESS_RATIO);
    }

    /** The share of a {@code flink-beam} TaskManager's limit left to Flink; the rest goes to the Python harnesses. */
    static final double PYTHON_TASK_MANAGER_PROCESS_RATIO = 0.6;

    private static Map<String, Object> model(String key, FlinkClusterSpec spec, Map<String, InstanceType> instanceTypes,
                                             Map<String, String> userConf, String image, String taskManagerImage,
                                             double taskManagerRatio) {
        int slots = cpus(instanceTypes, spec.taskManagerInstanceType());
        Map<String, Object> jobManager = new LinkedHashMap<>();
        jobManager.put("instanceType", spec.jobManagerInstanceType());
        jobManager.put("processMb", processMb(instanceTypes, spec.jobManagerInstanceType(), PROCESS_RATIO));
        Map<String, Object> taskManager = new LinkedHashMap<>();
        taskManager.put("instanceType", spec.taskManagerInstanceType());
        taskManager.put("processMb", processMb(instanceTypes, spec.taskManagerInstanceType(), taskManagerRatio));
        taskManager.put("slots", slots);
        taskManager.put("replicas", spec.taskManagers());

        Map<String, String> conf = new TreeMap<>();
        if (userConf != null) {
            userConf.forEach((k, v) -> {
                if (k != null && !clusterKey(k)) {
                    conf.put(k, v == null ? "" : v);
                }
            });
        }
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("service", serviceName(key));
        model.put("jobManagerName", serviceName(key));
        model.put("taskManagerName", taskManagerName(key));
        model.put("restAddress", restAddress(key));
        model.put("rpcPort", RPC_PORT);
        model.put("blobPort", BLOB_PORT);
        model.put("restPort", REST_PORT);
        model.put("image", image);
        model.put("taskManagerImage", taskManagerImage);
        model.put("jobManager", jobManager);
        model.put("taskManager", taskManager);
        model.put("taskManagers", spec.taskManagers());
        model.put("parallelism", slots * spec.taskManagers());
        model.put("conf", conf);
        return model;
    }

    /** Before the Job: the ConfigMap of the scripts (like run.sh), deleted by name at the end of the run. */
    static void createConfig(KubernetesClient client, FreemarkerRenderer renderer, Map<String, Object> root, String namespace) {
        ConfigMap scripts = client.configMaps().inNamespace(namespace)
                .load(renderer.renderFromTemplate("flink.cluster.configmap.yaml.ftl", root)).item();
        client.configMaps().inNamespace(namespace).resource(scripts).create();
    }

    /**
     * After the Job: the Service and the two Deployments, owned by it. A refusal (admission,
     * namespace quota, 403) deletes the Job — a run without a cluster would only wait out its deadline —
     * and returns the error to the caller.
     */
    static void deploy(KubernetesClient client, FreemarkerRenderer renderer, Map<String, Object> root,
                       String namespace, HasMetadata owner) {
        List<OwnerReference> owners = owner.getMetadata().getUid() == null ? List.of() : List.of(new OwnerReferenceBuilder()
                .withApiVersion(owner.getApiVersion())
                .withKind(owner.getKind())
                .withName(owner.getMetadata().getName())
                .withUid(owner.getMetadata().getUid())
                .build());
        try {
            Service service = client.services().inNamespace(namespace)
                    .load(renderer.renderFromTemplate("flink.jobmanager.service.yaml.ftl", root)).item();
            service.getMetadata().setOwnerReferences(owners);
            client.services().inNamespace(namespace).resource(service).create();
            for (String template : List.of("flink.jobmanager.deployment.yaml.ftl", "flink.taskmanager.deployment.yaml.ftl")) {
                Deployment deployment = client.apps().deployments().inNamespace(namespace)
                        .load(renderer.renderFromTemplate(template, root)).item();
                deployment.getMetadata().setOwnerReferences(owners);
                client.apps().deployments().inNamespace(namespace).resource(deployment).create();
            }
        } catch (RuntimeException e) {
            log.error("Run {}: Flink cluster refused, {} {} is deleted", root.get("key"), owner.getKind(),
                    owner.getMetadata().getName(), e);
            try {
                client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
            } catch (RuntimeException deletion) {
                log.error("Run {}: cannot delete the {} {}", root.get("key"), owner.getKind(),
                        owner.getMetadata().getName(), deletion);
            }
            throw e;
        }
    }

    private static int cpus(Map<String, InstanceType> instanceTypes, String instanceType) {
        InstanceType instance = instanceTypes == null || instanceType == null ? null : instanceTypes.get(instanceType);
        return instance == null ? 1 : Math.max(1, (int) Math.ceil(instance.getCpus()));
    }

    private static long processMb(Map<String, InstanceType> instanceTypes, String instanceType, double ratio) {
        InstanceType instance = instanceTypes == null || instanceType == null ? null : instanceTypes.get(instanceType);
        long memoryMb = instance == null || instance.getMemory() == null ? 1024 : instance.getMemory().toMegabytes();
        return Math.max(MIN_PROCESS_MB, (long) (memoryMb * ratio));
    }
}
