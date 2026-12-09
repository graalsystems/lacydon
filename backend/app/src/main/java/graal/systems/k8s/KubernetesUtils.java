package graal.systems.k8s;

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

import graal.systems.core.reactive.Blocking;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import reactor.util.retry.RetryBackoffSpec;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static java.time.Duration.ofMillis;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KubernetesUtils {
    public static final String POD_TYPE = "pod_type";
    public static final String TYPE = "type";
    public static final String RUN_ID = "run_id";
    public static final String JOB_ID = "job_id";
    public static final String WORKFLOW_ID = "workflow_id";
    public static final String WORKSPACE_ID = "workspace_id";
    public static final String DATAWAREHOUSE_ID = "datawarehouse_id";
    public static final String ENDPOINT_ID = "endpoint_id";
    public static final String PROJECT_ID = "project_id";
    public static final String TENANT_ID = "tenant_id";
    public static final String STREAM_ID = "stream_id";
    /**
     * Lot L1 (ADR 0083 §3, 2026-10-21) : les labels de CONFIANCE, posés par les gabarits de graal seul
     * ({@code graal.systems/*} est réservé côté utilisateur depuis le lot L0). Les lecteurs de la
     * plateforme ({@code RunEventWatcher}, {@code ResourceUsageSampler}) les préfèrent à toute autre clé.
     */
    public static final String TRUST_TENANT = "graal.systems/tenant";
    public static final String TRUST_PROJECT = "graal.systems/project";
    public static final String INSTANCE_TYPE = "instance_type";

    /** Le locataire d'un pod : le label de confiance, à défaut {@code tenant_id} (pods lancés avant le lot L1). */
    public static String tenantOf(Map<String, String> labels) {
        return trusted(labels, TRUST_TENANT, TENANT_ID);
    }

    /** Le projet d'un pod : le label de confiance, à défaut {@code project_id} (pods lancés avant le lot L1). */
    public static String projectOf(Map<String, String> labels) {
        return trusted(labels, TRUST_PROJECT, PROJECT_ID);
    }

    private static String trusted(Map<String, String> labels, String trusted, String legacy) {
        if (labels == null) {
            return null;
        }
        String value = labels.get(trusted);
        return value != null && !value.isBlank() ? value : labels.get(legacy);
    }

    private final static RetryBackoffSpec BACKOFF = Retry
            .backoff(5, ofMillis(1000))
            .filter(t -> {
                // If not KCE, retry
                if (!(t instanceof KubernetesClientException)) {
                    return true;
                }
                // if KCE, only retry exception not related to not found
                return t.getMessage().endsWith("Message: Not Found.");
            });

    /**
     * Supprime, PAR NOM, chaque ressource qui porte ces labels. {@code withLabels(..).delete()} de
     * fabric8 est un DELETE de collection (verbe {@code deletecollection}) que le Role
     * {@code graal-scheduler} n'accorde pas (infra, platform/graal-runtime) : 403, que ces ménages
     * avalaient — un run tué gardait son Job et ses pods, ses ConfigMaps restaient (dette 21).
     * {@code list} puis {@code delete} par nom : les deux verbes accordés.
     */
    public static <T extends io.fabric8.kubernetes.api.model.HasMetadata, L extends io.fabric8.kubernetes.api.model.KubernetesResourceList<T>> int deleteEach(
            io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<T, L, ? extends io.fabric8.kubernetes.client.dsl.Resource<T>> resources,
            Map<String, String> labels) {
        java.util.List<T> items = resources.withLabels(labels).list().getItems();
        for (T item : items) {
            resources.withName(item.getMetadata().getName()).delete();
        }
        return items.size();
    }

    @PostConstruct
    public void init() {
//        KubernetesDeserializer.registerCustomKind(AzureIdentity.GROUP + "/" + AzureIdentity.VERSION, AzureIdentity.KIND, AzureIdentity.class);
    }

    /**
     * Le ménage d'un job, d'un projet ou d'un locataire. Ne vise QUE les types que le Role
     * {@code graal-scheduler} accorde (infra, platform/graal-runtime) : Jobs, Deployments, Services,
     * ConfigMaps, NetworkPolicies, pods. Avant, il tentait aussi CronJobs, Ingresses, RBAC,
     * ServiceAccounts, ReplicaSets et six CRD Kubeflow — que le Role ne permet ni de créer ni de
     * supprimer : un 403 journalisé à chaque appel. Les Secrets ne sont pas listables (le Role ne
     * donne pas {@code list}) : celui d'un run part avec son Job (ownerReference, ADR 0025), les pods
     * avec leur Job ou leur Deployment. Chaque type est supprimé PAR NOM ({@link #deleteEach}) et
     * isolément : un échec n'empêche pas les autres.
     */
    public Mono<Void> deleteAllResourcesWithLabels(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels) {
        return deleteResourcesWithLabels(kubernetesClient, namespace, labels);
    }

    public Mono<Void> deleteResourcesWithLabels(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels) {
        return Mono.fromRunnable(() -> deleteEachKind(kubernetesClient, namespace, labels))
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    /**
     * Comme {@link #deleteAllResourcesWithLabels}, mais en ERREUR si un type n'a pas pu être supprimé (après avoir tenté
     * tous les autres) : l'appelant sait que des objets restent et peut les nommer (2026-11-24, {@code DELETE /jobs/{id}}
     * sur une cible injoignable — avant, chaque échec était avalé ici et le ménage se disait fait).
     */
    public Mono<Void> deleteResourcesWithLabelsOrFail(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels) {
        return Mono.fromRunnable(() -> {
                    List<String> failed = deleteEachKind(kubernetesClient, namespace, labels);
                    if (!failed.isEmpty()) {
                        throw new IllegalStateException("ménage incomplet dans " + namespace + " (" + String.join(", ", failed) + ")");
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    /** Chaque type, isolément ; rend ceux qui n'ont pas pu être supprimés (échec, ou ménage interrompu avant eux). */
    private static List<String> deleteEachKind(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels) {
        List<String> failed = new java.util.ArrayList<>();
        // Le Job d'abord (ses pods partent avec lui, propagation par défaut), puis le reste.
        deleteQuietly("jobs", labels, failed, () -> deleteEach(kubernetesClient.batch().v1().jobs().inNamespace(namespace), labels));
        deleteQuietly("deployments", labels, failed, () -> deleteEach(kubernetesClient.apps().deployments().inNamespace(namespace), labels));
        deleteQuietly("services", labels, failed, () -> deleteEach(kubernetesClient.services().inNamespace(namespace), labels));
        deleteQuietly("configmaps", labels, failed, () -> deleteEach(kubernetesClient.configMaps().inNamespace(namespace), labels));
        deleteQuietly("networkpolicies", labels, failed, () -> deleteEach(kubernetesClient.network().networkPolicies().inNamespace(namespace), labels));
        deleteQuietly("pods", labels, failed, () -> deleteEach(kubernetesClient.pods().inNamespace(namespace), labels));
        return failed;
    }

    private static void deleteQuietly(String kind, Map<String, String> labels, List<String> failed, java.util.function.IntSupplier delete) {
        // Ménage abandonné par son appelant (délai d'un DELETE /jobs dépassé, 2026-11-24) : le fil est interrompu, les
        // types suivants ne sont plus tentés — chacun attendrait encore fabric8 sur une cible injoignable.
        if (Thread.currentThread().isInterrupted()) {
            log.debug("Ménage abandonné avant les {} pour {}", kind, labels);
            failed.add(kind);
            return;
        }
        try {
            int n = delete.getAsInt();
            if (n > 0) {
                log.info("{} {} supprimé(s) pour {}", n, kind, labels);
            }
        } catch (RuntimeException e) {
            log.error("Can not delete {} for labels {}", kind, labels, e);
            failed.add(kind);
        }
    }

    /**
     * Un objet de run listé par {@link #findResourcesWithLabels} : son namespace, ses labels {@code job_id} et
     * {@code run_id}, et son {@code metadata.creationTimestamp} — {@code null} s'il manque ou ne se lit pas : l'objet
     * est alors tenu pour RÉCENT, donc jamais supprimé par le ménage.
     */
    public record RunObject(String namespace, String jobId, String runId, java.time.Instant created) {

        /** Plus jeune que {@code minAge} à {@code now}, ou d'âge inconnu. */
        public boolean youngerThan(java.time.Duration minAge, java.time.Instant now) {
            return this.created == null || this.created.isAfter(now.minus(minAge));
        }
    }

    /**
     * Les objets DE CE LOCATAIRE qui portent {@code job_id} et {@code run_id} : seulement les types listables par le Role.
     * Filtré par {@code tenant_id} côté apiserver (revue sécurité du 2026-11-25) : le namespace des runs est PARTAGÉ par
     * tous les locataires d'une infrastructure globale, et {@code clean-tenant} supprimait, comme « job inconnu », les
     * objets en cours des AUTRES locataires. Un objet sans {@code tenant_id} n'est jamais listé (donc jamais supprimé).
     * Chaque objet porte sa date de création (revue sécurité de K4, 2026-11-25) : le ménage ignore les objets récents,
     * ceux d'un run dont la ligne n'est pas encore validée ({@code KubernetesJobSchedulerAdapter#cleanTarget}).
     */
    public Flux<RunObject> findResourcesWithLabels(KubernetesClient kubernetesClient, String namespace, String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return Flux.error(new IllegalArgumentException("findResourcesWithLabels : locataire obligatoire"));
        }
        return Flux.merge(
                        wrapFlux(Blocking.call(() ->
                                Flux.fromStream(kubernetesClient.batch().jobs().inNamespace(namespace).withLabel(TENANT_ID, tenantId).withLabel(JOB_ID).withLabel(RUN_ID).list()
                                        .getItems().stream().map(runObject(namespace))))),
                        wrapFlux(Blocking.call(() ->
                                Flux.fromStream(kubernetesClient.configMaps().inNamespace(namespace).withLabel(TENANT_ID, tenantId).withLabel(JOB_ID).withLabel(RUN_ID).list()
                                        .getItems().stream().map(runObject(namespace))))),
                        wrapFlux(Blocking.call(() ->
                                Flux.fromStream(kubernetesClient.services().inNamespace(namespace).withLabel(TENANT_ID, tenantId).withLabel(JOB_ID).withLabel(RUN_ID).list()
                                        .getItems().stream().map(runObject(namespace))))),
                        wrapFlux(Blocking.call(() ->
                                Flux.fromStream(kubernetesClient.pods().inNamespace(namespace).withLabel(TENANT_ID, tenantId).withLabel(JOB_ID).withLabel(RUN_ID).list()
                                        .getItems().stream().map(runObject(namespace))))),
                        wrapFlux(Blocking.call(() ->
                                Flux.fromStream(kubernetesClient.network().networkPolicies().inNamespace(namespace).withLabel(TENANT_ID, tenantId).withLabel(JOB_ID).withLabel(RUN_ID).list()
                                        .getItems().stream().map(runObject(namespace))))),
                        wrapFlux(Blocking.call(() ->
                                Flux.fromStream(kubernetesClient.apps().deployments().inNamespace(namespace).withLabel(TENANT_ID, tenantId).withLabel(JOB_ID).withLabel(RUN_ID).list()
                                        .getItems().stream().map(runObject(namespace)))))
                );
    }

    private Flux<RunObject> wrapFlux(Mono<Flux<RunObject>> flux) {
        return flux
                .subscribeOn(Schedulers.boundedElastic()).flatMapMany(i -> i)
                .onErrorContinue((e, i) -> {
                    log.error("Can not retrieve Kubernetes ressources:", e);
                });
    }
    private Function<HasMetadata, RunObject> runObject(String namespace) {
        return i -> {
            Map<String, String> labels = i.getMetadata().getLabels();
            return new RunObject(namespace, labels.get(JOB_ID), labels.get(RUN_ID), creationTimestamp(i));
        };
    }

    /**
     * L'heure de l'APISERVER (revue sécurité de K2/K4, 2026-11-25, mineur 2) : l'en-tête {@code Date} de sa réponse à
     * {@code GET /version} (lisible par tout compte authentifié, quel que soit le Role ; un refus porte aussi l'en-tête),
     * vide si l'apiserver ne répond pas ou si l'en-tête manque ou ne se lit pas. BLOQUANT (≤ 15 s) : par
     * {@code Blocking.call}. C'est l'horloge des {@code creationTimestamp} que l'apiserver pose, pas celle de graal-api.
     */
    public static java.util.Optional<java.time.Instant> apiserverTime(KubernetesClient client) {
        try {
            io.fabric8.kubernetes.client.http.HttpClient http = client.getHttpClient();
            String base = client.getMasterUrl().toString();
            java.net.URI uri = java.net.URI.create(base.endsWith("/") ? base + "version" : base + "/version");
            io.fabric8.kubernetes.client.http.HttpResponse<String> response = http.sendAsync(
                            http.newHttpRequestBuilder().uri(uri).timeout(10, java.util.concurrent.TimeUnit.SECONDS).build(), String.class)
                    .get(15, java.util.concurrent.TimeUnit.SECONDS);
            return response.headers().entrySet().stream()
                    .filter(e -> "date".equalsIgnoreCase(e.getKey()) && e.getValue() != null && !e.getValue().isEmpty())
                    .map(e -> e.getValue().get(0))
                    .findFirst()
                    .map(KubernetesUtils::httpDate);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return java.util.Optional.empty();
        } catch (Exception e) {
            log.warn("Heure de l'apiserver illisible ({})", e.getClass().getSimpleName());
            return java.util.Optional.empty();
        }
    }

    /** Un en-tête {@code Date} (RFC 1123), ou {@code null}. */
    public static java.time.Instant httpDate(String value) {
        try {
            return java.time.ZonedDateTime.parse(value.strip(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    /** {@code metadata.creationTimestamp} (RFC 3339), ou {@code null} s'il manque ou ne se lit pas. */
    public static java.time.Instant creationTimestamp(HasMetadata object) {
        String value = object.getMetadata() == null ? null : object.getMetadata().getCreationTimestamp();
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return java.time.OffsetDateTime.parse(value).toInstant();
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }
}
