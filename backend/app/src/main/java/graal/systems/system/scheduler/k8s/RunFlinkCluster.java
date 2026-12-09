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
 * Le cluster Flink STANDALONE d'un run (ADR 0044, seconde étape) : un JobManager (Deployment
 * {@code fjm-<clé>} et son Service), {@code n} TaskManagers (Deployment {@code ftm-<clé>}), et la
 * ConfigMap de leurs scripts. Le pod du run (le Job) soumet : {@code flink run -m fjm-<clé>:8081}
 * pour un job {@code flink}, le pilote Beam ({@code --flinkMaster}) pour un job {@code beam}.
 *
 * <h2>Pourquoi ainsi</h2>
 * <ul>
 *   <li><strong>Sans CRD, sans opérateur, sans SA</strong> (ADR 0018) : seuls des verbes que le Role
 *       {@code graal-scheduler} accorde déjà ({@code create}/{@code delete} de deployments, services,
 *       configmaps). Le mode natif Kubernetes de Flink, qui crée ses pods par l'apiserver, est exclu
 *       (règle 8) ;</li>
 *   <li><strong>possédé par le Job du run</strong> : les Deployments et le Service portent une
 *       {@code ownerReference} vers lui — créés APRÈS lui, comme la NetworkPolicy du run — et le
 *       ramasse-miettes les supprime avec lui. {@code RunEventWatcher} les supprime dès la fin du run,
 *       sans attendre le TTL du Job ({@code ttlSecondsAfterFinished}, 1 h) ;</li>
 *   <li><strong>isolé</strong> : les pods portent {@code graal.systems/run-id} ; la NetworkPolicy du run
 *       (ADR 0019) les englobe — seul le run les joint, et ils ne joignent que ce que le run joint.</li>
 * </ul>
 *
 * <p>Tailles : {@code jobmanager.memory.process.size} et {@code taskmanager.memory.process.size} =
 * {@value #PROCESS_RATIO} de la mémoire de leur instance (la limite du conteneur) ; slots d'un
 * TaskManager = ses cœurs ; parallélisme par défaut = slots × TaskManagers.</p>
 */
@Slf4j
final class RunFlinkCluster {

    static final String MODEL = "flinkCluster";
    static final int RPC_PORT = 6123;
    static final int BLOB_PORT = 6124;
    static final int REST_PORT = 8081;
    static final double PROCESS_RATIO = 0.9;
    /** Le minimum que Flink accepte sans échouer au calcul de sa mémoire. */
    static final long MIN_PROCESS_MB = 768;

    /** Les clés que le cluster fixe lui-même : écartées de la {@code conf} de l'utilisateur. */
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

    /** L'adresse REST du JobManager, celle que le client et le pilote Beam visent. */
    static String restAddress(String key) {
        return serviceName(key) + ":" + REST_PORT;
    }

    static boolean clusterKey(String key) {
        return CLUSTER_KEYS.contains(key) || LocalRuntimeMode.flinkIgnored(key);
    }

    /** Le modèle {@value #MODEL} des gabarits {@code flink.*} : JobManager et TaskManagers sur la MÊME image. */
    static Map<String, Object> model(String key, FlinkClusterSpec spec, Map<String, InstanceType> instanceTypes,
                                     Map<String, String> userConf, String image) {
        return model(key, spec, instanceTypes, userConf, image, image, PROCESS_RATIO);
    }

    /**
     * Beam Python sur FlinkRunner (§3.22, 2026-11-09) : le JobManager sur {@code image} ({@code flink}), les
     * TaskManagers sur {@code taskManagerImage} ({@code flink-beam}, harnais SDK Python), dont la mémoire
     * Flink ne prend que {@value #PYTHON_TASK_MANAGER_PROCESS_RATIO} de la limite du conteneur : les harnais
     * {@code boot} (mode PROCESS) sont des processus Python HORS de la JVM, dans le même conteneur, que
     * {@code taskmanager.memory.process.size} ne compte pas.
     */
    static Map<String, Object> pythonModel(String key, FlinkClusterSpec spec, Map<String, InstanceType> instanceTypes,
                                           String image, String taskManagerImage) {
        return model(key, spec, instanceTypes, Map.of(), image, taskManagerImage, PYTHON_TASK_MANAGER_PROCESS_RATIO);
    }

    /** La part de la limite d'un TaskManager {@code flink-beam} laissée à Flink ; le reste va aux harnais Python. */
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

    /** Avant le Job : la ConfigMap des scripts (comme run.sh), supprimée par nom à la fin du run. */
    static void createConfig(KubernetesClient client, FreemarkerRenderer renderer, Map<String, Object> root, String namespace) {
        ConfigMap scripts = client.configMaps().inNamespace(namespace)
                .load(renderer.renderFromTemplate("flink.cluster.configmap.yaml.ftl", root)).item();
        client.configMaps().inNamespace(namespace).resource(scripts).create();
    }

    /**
     * Après le Job : le Service et les deux Deployments, possédés par lui. Un refus (admission,
     * quota du namespace, 403) supprime le Job — un run sans cluster ne ferait qu'attendre son délai —
     * et remonte l'erreur à l'appelant.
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
            log.error("Run {} : cluster Flink refusé, le {} {} est supprimé", root.get("key"), owner.getKind(),
                    owner.getMetadata().getName(), e);
            try {
                client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
            } catch (RuntimeException deletion) {
                log.error("Run {} : suppression du {} {} impossible", root.get("key"), owner.getKind(),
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
