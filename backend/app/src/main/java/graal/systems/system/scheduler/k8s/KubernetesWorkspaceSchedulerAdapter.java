package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.*;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.Blob;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.WorkspaceKeys;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import java.nio.charset.StandardCharsets;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Optional;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KubernetesWorkspaceSchedulerAdapter implements WorkspaceSchedulerAdapter {

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final KubernetesUtils kubernetesUtils;
    private final NamespaceUtils namespaceUtils;
    private final RuntimeImageResolver runtimeImageResolver;
    private final RunNetworkPolicies runNetworkPolicies;
    private final WorkspaceKeys workspaceKeys;




    @Override
    public Mono<Workspace> create(Tenant tenant, Workspace workspace) {
        // The type, the key and the image BEFORE any cluster object: a workspace that cannot be served
        // answers 501 without leaving anything behind.
        final String[] imageAndVersion;
        try {
            requireServable(this.workspaceKeys, workspace);
            imageAndVersion = imageAndVersion(this.runtimeImageResolver, workspace);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return Mono.zip(
                        this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId()),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(e -> e.getId())
                )
                .flatMap(t2 -> {
                    Infrastructure infrastructure = t2.getT1();
                    Optional<graal.systems.core.InternalException> refused = RelayedWorkloads.refusal(tenant, infrastructure, this.namespaceUtils, "workspace", this.kubernetesClientFactory);
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    KubernetesTarget target = (KubernetesTarget) infrastructure.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                                String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                                String key = Utils.sig40(workspace.getId());
                                Map<String, Object> root = model(this.workspaceKeys, this.runNetworkPolicies.platformApiLabels(), tenant, workspace, t2.getT2(), key, namespace, imageAndVersion);
                                // ADR 0028: one NetworkPolicy (ingress from the platform only), one
                                // Deployment, one Service. Neither ServiceAccount, nor RoleBinding, nor Secret, nor
                                // Ingress, nor ConfigMap.
                                this.runNetworkPolicies.deploy(kubernetesClient, this.freemarkerRenderer, root, namespace, key,
                                        this.runNetworkPolicies.platformNamespace(), () -> {
                                            Deployment deployment = kubernetesClient.apps().deployments().inNamespace(namespace)
                                                    .load(this.freemarkerRenderer.renderFromTemplate("workspace.deployment.yaml.ftl", root)).item();
                                            return kubernetesClient.apps().deployments().inNamespace(namespace).resource(deployment).create();
                                        });
                                io.fabric8.kubernetes.api.model.Service service = kubernetesClient.services().inNamespace(namespace)
                                        .load(this.freemarkerRenderer.renderFromTemplate("workspace.service.yaml.ftl", root)).item();
                                kubernetesClient.services().inNamespace(namespace).resource(service).create();
                                if (RuntimeImageResolver.KERNEL.equals(workspace.getType())) {
                                    kernelServer(kubernetesClient, namespace, Utils.workspaceResourceName(workspace.getId()), tenant, workspace);
                                }
                                return workspace;
                            })
                            .subscribeOn(Schedulers.boundedElastic());
                });
    }

    /**
     * The kernel server of a session (ADR 0042 §5): {@code graal_kernel_server.py}, shipped with graal-api,
     * in a ConfigMap mounted by the pod. Created AFTER the Deployment, with an {@code ownerReference} to
     * it (the Role grants neither {@code patch} nor {@code update} on ConfigMaps): the pod waits for its
     * volume a few seconds, and the ConfigMap goes with the workspace.
     */
    private void kernelServer(io.fabric8.kubernetes.client.KubernetesClient kubernetesClient, String namespace, String name,
                              Tenant tenant, Workspace workspace) {
        Deployment owner = kubernetesClient.apps().deployments().inNamespace(namespace).withName(name).get();
        String script;
        try (java.io.InputStream in = KubernetesWorkspaceSchedulerAdapter.class.getResourceAsStream("/kernel/graal_kernel_server.py")) {
            script = new String(java.util.Objects.requireNonNull(in, "graal_kernel_server.py missing from the jar").readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        io.fabric8.kubernetes.api.model.ConfigMapBuilder configMap = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata()
                .withName(name + "-kernel")
                .withNamespace(namespace)
                .addToLabels("tenant_id", tenant.getId())
                .addToLabels("workspace_id", workspace.getId())
                .endMetadata()
                .addToData("graal_kernel_server.py", script);
        if (owner != null) {
            configMap.editMetadata().addNewOwnerReference()
                    .withApiVersion("apps/v1").withKind("Deployment").withName(owner.getMetadata().getName())
                    .withUid(owner.getMetadata().getUid()).withBlockOwnerDeletion(false).withController(false)
                    .endOwnerReference().endMetadata();
        }
        kubernetesClient.configMaps().inNamespace(namespace).resource(configMap.build()).create();
    }

    /**
     * The port on which the tool listens in the pod. The infra NetworkPolicy only opens, from the platform
     * to {@code graal-run}, 4180, 8080, 8888 and 8787: grafana, superset, metabase and zeppelin are
     * configured to listen on 8080 (template variables), not on their original port (3000, 8088).
     */
    static int toolPort(String type) {
        return switch (type) {
            case RuntimeImageResolver.JUPYTER -> 8888;
            case RuntimeImageResolver.RSTUDIO -> 8787;
            default -> 8080;
        };
    }

    /** Per-container cap of the tenant LimitRange set by the operator (Kyverno): beyond it, the pod is refused. */
    static final double MAX_CPU = 2;
    static final double MAX_MEMORY_MB = 4096;

    /**
     * The workspace resources: those of the instance type, raised to the tool's FLOOR, bounded by the
     * LimitRange. Measured on dev on 2026-10-19: Metabase on the D0 instance (250m / 512M) had 121 MB of JVM
     * heap, crashed at first startup then never became ready. Zeppelin (JVM, interpreters) has the same
     * need; Superset (gunicorn) a bit less. The other tools keep the instance type as is.
     *
     * @return {@code [cpu, memory in MB]}
     */
    static double[] resources(String type, double cpus, double memoryMb) {
        double[] floor = switch (type == null ? "" : type) {
            case "metabase", "zeppelin" -> new double[]{1, 2048};
            case "superset" -> new double[]{0.5, 1024};
            default -> new double[]{0, 0};
        };
        return new double[]{Math.min(MAX_CPU, Math.max(cpus, floor[0])), Math.min(MAX_MEMORY_MB, Math.max(memoryMb, floor[1]))};
    }

    /** The model of the {@code workspace.*.yaml.ftl} templates and of the workspace NetworkPolicy. */
    static Map<String, Object> model(WorkspaceKeys keys, Map<String, String> platformApiLabels, Tenant tenant, Workspace workspace, Map<String, InstanceType> instanceTypes,
                                     String key, String namespace, String[] imageAndVersion) {
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("workspace", workspace);
        root.put("instanceTypes", instanceTypes);
        root.put("key", key);
        // Deployment and Service: a single name, which starts with a letter (DNS-1035).
        root.put("name", Utils.workspaceResourceName(workspace.getId()));
        root.put("namespace", namespace);
        root.put("image", imageAndVersion[0]);
        root.put("version", imageAndVersion[1]);
        root.put("toolPort", toolPort(workspace.getType()));
        root.put("toolCredential", keys.toolCredential(workspace.getType(), workspace.getId()));
        InstanceType instanceType = instanceTypes.get(workspace.getInstanceType());
        double[] resources = resources(workspace.getType(), instanceType == null ? 0 : instanceType.getCpus(),
                instanceType == null || instanceType.getMemory() == null ? 0 : instanceType.getMemory().toMegabytes());
        root.put("cpu", resources[0]);
        root.put("memoryMb", (long) resources[1]);
        // The run NetworkPolicy selects its pods by `run.id`: for a workspace, its id. Ingress
        // is only opened to graal-api's pods, the relay (not to the whole platform namespace).
        root.put("run", Map.of("id", workspace.getId()));
        root.put("ingressPodLabels", platformApiLabels);
        return root;
    }

    /**
     * Only {@code vscode}, {@code jupyter}, {@code rstudio} (ADR 0028), {@code kernel} (sessions, ADR 0042 §5)
     * and, since 2026-10-19, {@code grafana}, {@code superset}, {@code metabase} and {@code zeppelin}
     * (same model: one Harbor container, a tool that only admits the relay) are served, and only if
     * the workspaces key is set. The other types ({@code sas-studio}, {@code livecoding}…) pulled
     * images and sidecars outside Harbor: 501 until they are redone on this model.
     */
    static void requireServable(WorkspaceKeys keys, Workspace workspace) {
        if (!RuntimeImageResolver.MANAGED_WORKSPACES.contains(workspace.getType())) {
            throw new FeatureDisabledException("workspace/" + workspace.getType());
        }
        if (!keys.enabled()) {
            throw new FeatureDisabledException(WorkspaceKeys.FEATURE);
        }
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data) {
        return InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, workspace.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.WORKSPACE_ID, workspace.getId());

                        Pod remotePod = kubernetesClient.pods()
                                .inNamespace(namespace)
                                .withLabels(labels)
                                .list().getItems().stream().findFirst()
                                .orElse(null);

                        if (remotePod == null) {
                            return Mono.error(StandardErrorCodes.WORKSPACE_NOT_RUNNING.wrapAsException(workspace.getId()));
                        }

                        String basePath = switch (workspace.getType()) {
                            case "sas-studio" -> "/home/coder/projects";
                            case "vscode" -> "/home/coder/projects";
                            case "jupyter" -> "/home/jovyan/work";
                            case "rstudio" -> "/home/graal";
                            // The workspace volume (ZEPPELIN_NOTEBOOK_DIR=/workspace/notebook); /opt/zeppelin
                            // belongs to root in the graal-runtime/zeppelin image.
                            case "zeppelin" -> "/workspace";
                            default -> null;
                        };
                        if (basePath == null) {
                            // superset, metabase, grafana: no working directory. Explicit 400, not 500.
                            return Mono.error(StandardErrorCodes.WORKSPACE_INVALID.wrapAsException(
                                    "no file upload in a " + workspace.getType() + " workspace"));
                        }

                        return data
                                .map(blob -> {
                                            String file = (path.endsWith("/") ? path : (path + "/")) + blob.getMetadata().getFilename();
                                            if (!file.startsWith("/")) {
                                                file = "/" + file;
                                            }
                                            String finalFile = basePath + file;
                                            log.debug("Upload file {} in {} in pod {} in namespace {}", blob.getMetadata(), finalFile, remotePod.getMetadata().getName(), remotePod.getMetadata().getNamespace());

                                            PipedOutputStream osPipe = new PipedOutputStream();
                                            PipedInputStream isPipe;
                                            try {
                                                isPipe = new PipedInputStream(osPipe);
                                                DataBufferUtils.write(blob.toDataBuffer(), osPipe)
                                                        .subscribeOn(Schedulers.boundedElastic())
                                                        .doOnComplete(() -> {
                                                            try {
                                                                osPipe.close();
                                                            } catch (IOException ignored) {
                                                            }
                                                        })
                                                        .subscribe(DataBufferUtils.releaseConsumer());
                                            } catch (IOException e) {
                                                throw new RuntimeException(e);
                                            }

                                            return kubernetesClient.pods()
                                                    .inNamespace(namespace)
                                                    .withName(remotePod.getMetadata().getName())
                                                    .inContainer("workspace")
                                                    .file(finalFile)
                                                    .upload(isPipe);
                                        }
                                )
                                .collectList();
                    });
                })
                .then();
    }

    @Override
    public Mono<Void> start(Tenant tenant, Workspace workspace) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId())
                // Debt 58: without infrastructure, nothing is started or stopped — say so, not a silent 202 (debt 29).
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(workspace.getInfrastructureId())))
                .flatMap(i -> {
                    Optional<graal.systems.core.InternalException> refused = RelayedWorkloads.refusal(tenant, i, this.namespaceUtils, "workspace", this.kubernetesClientFactory);
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.WORKSPACE_ID, workspace.getId());

                        // By label, not by name (2026-10-03): works for workspaces created under the old name
                        // `<sig40>-workspace` as well as under the new `ws-<sig40>`.
                        return setReplicas(kubernetesClient, namespace, labels, 1);
                    });
                })
                .then();
    }

    /**
     * Sets {@code spec.replicas} of the workspace Deployments through a JSON merge PATCH, without
     * {@code resourceVersion}. Before 2026-12-08: {@code edit()} (read then JSON patch carrying
     * the version read) — a Deployment modified between the two (controller writing its status,
     * restarted startup) returned 409 Conflict, and startup answered 500 (seen on dev on 2026-12-06,
     * retrying was enough). The merge patch only sets the wanted field: nothing to conflict with.
     * {@code scale()} remains excluded: the deployments/scale subresource is not granted by the
     * graal-scheduler Role.
     */
    static int setReplicas(io.fabric8.kubernetes.client.KubernetesClient client, String namespace,
                           Map<String, String> labels, int replicas) {
        int patched = 0;
        for (io.fabric8.kubernetes.api.model.apps.Deployment d : client.apps().deployments()
                .inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.apps().deployments().inNamespace(namespace).withName(d.getMetadata().getName())
                    .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(
                                    io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                            "{\"spec\":{\"replicas\":" + replicas + "}}");
            patched++;
        }
        return patched;
    }

    @Override
    public Mono<Void> stop(Tenant tenant, Workspace workspace) {
        return InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, workspace.getInfrastructureId())
                // Debt 58: without infrastructure, nothing is started or stopped — say so, not a silent 202 (debt 29).
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(workspace.getInfrastructureId())))
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.WORKSPACE_ID, workspace.getId());

                        // By label, not by name (2026-10-03): works for workspaces created under the old name
                        // `<sig40>-workspace` as well as under the new `ws-<sig40>`.
                        return setReplicas(kubernetesClient, namespace, labels, 0);
                    });
                })
                .then();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Workspace workspace) {
        return InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, workspace.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.WORKSPACE_ID, workspace.getId());
                        return this.kubernetesUtils.deleteAllResourcesWithLabels(kubernetesClient, namespace, labels);
                    });
                })
                .then();
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, String cursor) {
        return null;
    }

    @Override
    public Mono<String> findStatus(Tenant tenant, Workspace workspace) {
        return InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, workspace.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.WORKSPACE_ID, workspace.getId());

                        Pod remotePod = kubernetesClient.pods()
                                .inNamespace(namespace)
                                .withLabels(labels)
                                .list().getItems().stream().findFirst()
                                .orElse(null);

                        return statusOf(remotePod);
                    });
                });
    }

    /**
     * The state of a workspace read from its pod. A pod that is PRESENT but not ready yet (image being pulled,
     * container starting) is {@code starting}, not {@code stopped}: the console only re-reads a workspace
     * while it is in a transition state ({@code starting}, {@code pending}, {@code stopping}). With
     * {@code stopped}, it stopped re-reading right after creation, and "Open" stayed greyed out once
     * the pod was ready (measured on dev on 2026-10-16: Jupyter Ready, button disabled 8 min). On
     * k3d, the cached image made the pod ready before the first read: the flaw did not show.
     */
    static String statusOf(Pod pod) {
        if (pod == null) {
            return "stopped";
        }
        if (pod.getMetadata() != null && pod.getMetadata().getDeletionTimestamp() != null) {
            return "stopping";
        }
        PodStatus podStatus = pod.getStatus();
        if (podStatus != null && "Failed".equals(podStatus.getPhase())) {
            return "failed";
        }
        List<ContainerStatus> containers = podStatus == null || podStatus.getContainerStatuses() == null
                ? List.of() : podStatus.getContainerStatuses();
        boolean ready = !containers.isEmpty() && containers.stream()
                .allMatch(c -> Boolean.TRUE.equals(c.getStarted()) && Boolean.TRUE.equals(c.getReady()));
        return ready ? "running" : "starting";
    }

    /**
     * The container image of a workspace (D1 of 2026-09-29, ADR 0028, ADR 0030).
     *
     * <p>{@code vscode} and {@code jupyter} read {@code graal.runtime.images.<type>}
     * ({@code GRAAL_RUNTIME_IMAGE_VSCODE}, {@code _JUPYTER}), like jobs (ADR 0016): a
     * FULL reference of the Harbor project {@code graal-runtime}, pulled BY DIGEST
     * ({@code repo:tag@sha256:<64 hex>}, the supply chain rule). Empty: the type
     * answers <strong>501 {@code feature_disabled}</strong> ({@code runtime-image/<type>}), never a
     * Docker Hub pull. Without a digest: explicit refusal, before any cluster object.</p>
     *
     * @return {@code [image, version]} for the model: {@code version} is {@code tag@sha256:…}, and the
     * template renders {@code image: <image>:<version>}
     */
    static String[] imageAndVersion(RuntimeImageResolver resolver, Workspace workspace) {
        String reference = resolver.require(workspace.getType());
        int at = reference.indexOf('@');
        String named = at < 0 ? reference : reference.substring(0, at);
        int colon = named.lastIndexOf(':');
        if (at < 0 || !reference.substring(at + 1).matches("sha256:[0-9a-f]{64}") || colon <= named.lastIndexOf('/')) {
            // A badly pinned image is an operator configuration, not an outage: the type cannot be
            // served here, 501 `runtime-image/<type>` like a missing image (before: IllegalStateException,
            // hence 500 UNKNOWN, measured on 2026-11-01). The log names the setting and the rule.
            log.error("The image of workspace '{}' must be pulled by digest, tag included (repo:tag@sha256:<64 hex>): {}{}={} — type disabled (501)",
                    workspace.getType(), RuntimeImageResolver.PREFIX, workspace.getType(), reference);
            throw new FeatureDisabledException("runtime-image/" + workspace.getType());
        }
        return new String[]{named.substring(0, colon), reference.substring(colon + 1)};
    }

}
