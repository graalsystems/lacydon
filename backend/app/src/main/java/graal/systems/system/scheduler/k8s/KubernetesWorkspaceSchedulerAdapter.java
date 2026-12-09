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
        // Le type, la clé et l'image AVANT tout objet du cluster : un espace qui ne peut pas être servi
        // répond 501 sans rien laisser derrière lui.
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
                                // ADR 0028 : une NetworkPolicy (entrée depuis la plateforme seulement), un
                                // Deployment, un Service. Ni ServiceAccount, ni RoleBinding, ni Secret, ni
                                // Ingress, ni ConfigMap.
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
     * Le serveur de noyau d'une session (ADR 0042 §5) : {@code graal_kernel_server.py}, livré avec graal-api,
     * dans une ConfigMap montée par le pod. Créée APRÈS le Deployment, avec une {@code ownerReference} vers
     * lui (le Role n'accorde ni {@code patch} ni {@code update} sur les ConfigMaps) : le pod attend son
     * volume quelques secondes, et la ConfigMap part avec l'espace.
     */
    private void kernelServer(io.fabric8.kubernetes.client.KubernetesClient kubernetesClient, String namespace, String name,
                              Tenant tenant, Workspace workspace) {
        Deployment owner = kubernetesClient.apps().deployments().inNamespace(namespace).withName(name).get();
        String script;
        try (java.io.InputStream in = KubernetesWorkspaceSchedulerAdapter.class.getResourceAsStream("/kernel/graal_kernel_server.py")) {
            script = new String(java.util.Objects.requireNonNull(in, "graal_kernel_server.py absent du jar").readAllBytes(), StandardCharsets.UTF_8);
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
     * Le port sur lequel l'outil écoute dans le pod. La NetworkPolicy de l'infra n'ouvre, de la plateforme
     * vers {@code graal-run}, que 4180, 8080, 8888 et 8787 : grafana, superset, metabase et zeppelin sont
     * réglés pour écouter sur 8080 (variables du gabarit), pas sur leur port d'origine (3000, 8088).
     */
    static int toolPort(String type) {
        return switch (type) {
            case RuntimeImageResolver.JUPYTER -> 8888;
            case RuntimeImageResolver.RSTUDIO -> 8787;
            default -> 8080;
        };
    }

    /** Plafond par conteneur du LimitRange du locataire posé par l'exploitant (Kyverno) : au-delà, le pod est refusé. */
    static final double MAX_CPU = 2;
    static final double MAX_MEMORY_MB = 4096;

    /**
     * Les ressources de l'espace : celles du type d'instance, relevées au PLANCHER de l'outil, bornées par le
     * LimitRange. Mesuré sur dev le 2026-10-19 : Metabase sur l'instance D0 (250m / 512M) avait 121 Mo de tas
     * JVM, plantait au premier démarrage puis ne devenait jamais prêt. Zeppelin (JVM, interpréteurs) a le même
     * besoin ; Superset (gunicorn) un peu moins. Les autres outils gardent le type d'instance tel quel.
     *
     * @return {@code [cpu, mémoire en Mo]}
     */
    static double[] resources(String type, double cpus, double memoryMb) {
        double[] floor = switch (type == null ? "" : type) {
            case "metabase", "zeppelin" -> new double[]{1, 2048};
            case "superset" -> new double[]{0.5, 1024};
            default -> new double[]{0, 0};
        };
        return new double[]{Math.min(MAX_CPU, Math.max(cpus, floor[0])), Math.min(MAX_MEMORY_MB, Math.max(memoryMb, floor[1]))};
    }

    /** Le modèle des gabarits {@code workspace.*.yaml.ftl} et de la NetworkPolicy de l'espace. */
    static Map<String, Object> model(WorkspaceKeys keys, Map<String, String> platformApiLabels, Tenant tenant, Workspace workspace, Map<String, InstanceType> instanceTypes,
                                     String key, String namespace, String[] imageAndVersion) {
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("workspace", workspace);
        root.put("instanceTypes", instanceTypes);
        root.put("key", key);
        // Deployment et Service : un seul nom, qui commence par une lettre (DNS-1035).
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
        // La NetworkPolicy de run choisit ses pods par `run.id` : pour un espace, son id. L'entrée
        // n'est ouverte qu'aux pods de graal-api, le relais (pas à tout le namespace de la plateforme).
        root.put("run", Map.of("id", workspace.getId()));
        root.put("ingressPodLabels", platformApiLabels);
        return root;
    }

    /**
     * Seuls {@code vscode}, {@code jupyter}, {@code rstudio} (ADR 0028), {@code kernel} (sessions, ADR 0042 §5)
     * et, depuis le 2026-10-19, {@code grafana}, {@code superset}, {@code metabase} et {@code zeppelin}
     * (même modèle : un conteneur Harbor, un outil qui n'admet que le relais) sont servis, et seulement si
     * la clé des espaces est posée. Les autres types ({@code sas-studio}, {@code livecoding}…) tiraient des
     * images et des sidecars hors Harbor : 501 jusqu'à leur reprise sur ce modèle.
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
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId())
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
                            // Le volume de l'espace (ZEPPELIN_NOTEBOOK_DIR=/workspace/notebook) ; /opt/zeppelin
                            // appartient à root dans l'image graal-runtime/zeppelin.
                            case "zeppelin" -> "/workspace";
                            default -> null;
                        };
                        if (basePath == null) {
                            // superset, metabase, grafana : pas de dossier de travail. 400 nommé, pas 500.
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
                // Dette 58 : sans infrastructure, rien n'est démarré ni arrêté — le dire, pas un 202 muet (dette 29).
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

                        // Par label, pas par nom (2026-10-03) : vaut pour les espaces créés sous l'ancien nom
                        // `<sig40>-workspace` comme sous le nouveau `ws-<sig40>`.
                        return setReplicas(kubernetesClient, namespace, labels, 1);
                    });
                })
                .then();
    }

    /**
     * Pose {@code spec.replicas} des Deployments de l'espace par un PATCH JSON merge, sans
     * {@code resourceVersion}. Avant le 2026-12-08 : {@code edit()} (lecture puis JSON patch portant
     * la version lue) — un Deployment modifié entre les deux (contrôleur qui écrit son statut,
     * démarrage relancé) rendait 409 Conflict, et le démarrage répondait 500 (vu sur dev le 2026-12-06,
     * relancer suffisait). Le merge patch ne pose que le champ voulu : rien à mettre en conflit.
     * {@code scale()} reste exclu : la sous-ressource deployments/scale n'est pas accordée par le Role
     * graal-scheduler.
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
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId())
                // Dette 58 : sans infrastructure, rien n'est démarré ni arrêté — le dire, pas un 202 muet (dette 29).
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(workspace.getInfrastructureId())))
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.WORKSPACE_ID, workspace.getId());

                        // Par label, pas par nom (2026-10-03) : vaut pour les espaces créés sous l'ancien nom
                        // `<sig40>-workspace` comme sous le nouveau `ws-<sig40>`.
                        return setReplicas(kubernetesClient, namespace, labels, 0);
                    });
                })
                .then();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Workspace workspace) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId())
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
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId())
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
     * L'état d'un espace lu sur son pod. Un pod PRÉSENT mais pas encore prêt (image en cours de tirage,
     * conteneur qui démarre) est {@code starting}, pas {@code stopped} : la console ne relit un espace
     * que dans un état de transition ({@code starting}, {@code pending}, {@code stopping}). Avec
     * {@code stopped}, elle cessait de relire juste après la création, et « Ouvrir » restait grisé une
     * fois le pod prêt (mesuré sur dev le 2026-10-16 : Jupyter Ready, bouton désactivé 8 min). Sur
     * k3d, l'image en cache rendait le pod prêt avant la première lecture : le défaut ne se voyait pas.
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
     * L'image du conteneur d'un espace de travail (D1 du 2026-09-29, ADR 0028, ADR 0030).
     *
     * <p>{@code vscode} et {@code jupyter} lisent {@code graal.runtime.images.<type>}
     * ({@code GRAAL_RUNTIME_IMAGE_VSCODE}, {@code _JUPYTER}), comme les jobs (ADR 0016) : une
     * référence COMPLÈTE du projet Harbor {@code graal-runtime}, tirée PAR DIGEST
     * ({@code repo:tag@sha256:<64 hex>}, la règle de la chaîne d'approvisionnement). Vide : le type
     * répond <strong>501 {@code feature_disabled}</strong> ({@code runtime-image/<type>}), jamais un
     * pull de Docker Hub. Sans digest : refus explicite, avant tout objet du cluster.</p>
     *
     * @return {@code [image, version]} pour le modèle : {@code version} est {@code tag@sha256:…}, et le
     * gabarit rend {@code image: <image>:<version>}
     */
    static String[] imageAndVersion(RuntimeImageResolver resolver, Workspace workspace) {
        String reference = resolver.require(workspace.getType());
        int at = reference.indexOf('@');
        String named = at < 0 ? reference : reference.substring(0, at);
        int colon = named.lastIndexOf(':');
        if (at < 0 || !reference.substring(at + 1).matches("sha256:[0-9a-f]{64}") || colon <= named.lastIndexOf('/')) {
            // Une image mal épinglée est une configuration de l'exploitant, pas une panne : le type n'est pas
            // servable ici, 501 `runtime-image/<type>` comme une image absente (avant : IllegalStateException,
            // donc 500 UNKNOWN, mesuré le 2026-11-01). Le journal nomme le réglage et la règle.
            log.error("L'image de l'espace de travail « {} » doit être tirée par digest, tag compris (repo:tag@sha256:<64 hex>) : {}{}={} — type coupé (501)",
                    workspace.getType(), RuntimeImageResolver.PREFIX, workspace.getType(), reference);
            throw new FeatureDisabledException("runtime-image/" + workspace.getType());
        }
        return new String[]{named.substring(0, colon), reference.substring(colon + 1)};
    }

}
