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
     * Lot L1 (ADR 0083 §3, 2026-10-21): the TRUSTED labels, set by graal templates only
     * ({@code graal.systems/*} has been reserved on the user side since lot L0). The platform's readers
     * ({@code RunEventWatcher}, {@code ResourceUsageSampler}) prefer them to any other key.
     */
    public static final String TRUST_TENANT = "graal.systems/tenant";
    public static final String TRUST_PROJECT = "graal.systems/project";
    public static final String INSTANCE_TYPE = "instance_type";

    /** The tenant of a pod: the trusted label, failing that {@code tenant_id} (pods launched before lot L1). */
    public static String tenantOf(Map<String, String> labels) {
        return trusted(labels, TRUST_TENANT, TENANT_ID);
    }

    /** The project of a pod: the trusted label, failing that {@code project_id} (pods launched before lot L1). */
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
     * Deletes, BY NAME, each resource that carries these labels. fabric8's {@code withLabels(..).delete()}
     * is a collection DELETE (verb {@code deletecollection}) that the Role
     * {@code graal-scheduler} does not grant (infra, platform/graal-runtime): 403, which these cleanups
     * swallowed — a killed run kept its Job and pods, its ConfigMaps remained (debt 21).
     * {@code list} then {@code delete} by name: the two verbs granted.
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
     * The cleanup of a job, a project or a tenant. Only targets the types that the Role
     * {@code graal-scheduler} grants (infra, platform/graal-runtime): Jobs, Deployments, Services,
     * ConfigMaps, NetworkPolicies, pods. Before, it also tried CronJobs, Ingresses, RBAC,
     * ServiceAccounts, ReplicaSets and six Kubeflow CRDs — which the Role allows neither creating nor
     * deleting: a logged 403 on each call. Secrets cannot be listed (the Role does not
     * grant {@code list}): a run's secret goes with its Job (ownerReference, ADR 0025), pods
     * with their Job or Deployment. Each type is deleted BY NAME ({@link #deleteEach}) and
     * in isolation: one failure does not prevent the others.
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
     * Like {@link #deleteAllResourcesWithLabels}, but in ERROR if a type could not be deleted (after trying
     * all the others): the caller knows that objects remain and can name them (2026-11-24, {@code DELETE /jobs/{id}}
     * on an unreachable target — before, each failure was swallowed here and the cleanup claimed to be done).
     */
    public Mono<Void> deleteResourcesWithLabelsOrFail(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels) {
        return Mono.fromRunnable(() -> {
                    List<String> failed = deleteEachKind(kubernetesClient, namespace, labels);
                    if (!failed.isEmpty()) {
                        throw new IllegalStateException("incomplete cleanup in " + namespace + " (" + String.join(", ", failed) + ")");
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    /**
     * Deletes what holds the PROGRAM of a run: its Job, or the Deployment of a {@code continuous} one (their pods go with them).
     * In ERROR when it could not: the program may go on. The rest of a run's objects runs nothing and is for
     * {@link #deleteResourcesWithLabels}; the Deployments are only asked for where one holds the program, a kubeconfig made for
     * ordinary jobs may grant nothing on them.
     */
    public Mono<Void> deleteProgramWithLabels(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels, boolean continuous) {
        return Mono.<Void>fromRunnable(() -> {
                    int jobs = deleteEach(kubernetesClient.batch().v1().jobs().inNamespace(namespace), labels);
                    int deployments = continuous ? deleteEach(kubernetesClient.apps().deployments().inNamespace(namespace), labels) : 0;
                    log.info("{} jobs and {} deployments deleted for {}", jobs, deployments, labels);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** Each type, in isolation; returns those that could not be deleted (failure, or cleanup interrupted before them). */
    private static List<String> deleteEachKind(KubernetesClient kubernetesClient, String namespace, Map<String, String> labels) {
        List<String> failed = new java.util.ArrayList<>();
        // The Job first (its pods go with it, default propagation), then the rest.
        deleteQuietly("jobs", labels, failed, () -> deleteEach(kubernetesClient.batch().v1().jobs().inNamespace(namespace), labels));
        deleteQuietly("deployments", labels, failed, () -> deleteEach(kubernetesClient.apps().deployments().inNamespace(namespace), labels));
        deleteQuietly("services", labels, failed, () -> deleteEach(kubernetesClient.services().inNamespace(namespace), labels));
        deleteQuietly("configmaps", labels, failed, () -> deleteEach(kubernetesClient.configMaps().inNamespace(namespace), labels));
        deleteQuietly("networkpolicies", labels, failed, () -> deleteEach(kubernetesClient.network().networkPolicies().inNamespace(namespace), labels));
        deleteQuietly("pods", labels, failed, () -> deleteEach(kubernetesClient.pods().inNamespace(namespace), labels));
        return failed;
    }

    private static void deleteQuietly(String kind, Map<String, String> labels, List<String> failed, java.util.function.IntSupplier delete) {
        // Cleanup abandoned by its caller (timeout of a DELETE /jobs exceeded, 2026-11-24): the thread is interrupted,
        // the following types are no longer attempted — each would still wait for fabric8 on an unreachable target.
        if (Thread.currentThread().isInterrupted()) {
            log.debug("Cleanup abandoned before the {} for {}", kind, labels);
            failed.add(kind);
            return;
        }
        try {
            int n = delete.getAsInt();
            if (n > 0) {
                log.info("{} {} deleted for {}", n, kind, labels);
            }
        } catch (RuntimeException e) {
            log.error("Can not delete {} for labels {}", kind, labels, e);
            failed.add(kind);
        }
    }

    /**
     * A run object listed by {@link #findResourcesWithLabels}: its namespace, its {@code job_id} and
     * {@code run_id} labels, and its {@code metadata.creationTimestamp} — {@code null} if missing or unreadable:
     * the object is then considered RECENT, hence never deleted by the cleanup.
     */
    public record RunObject(String namespace, String jobId, String runId, java.time.Instant created) {

        /** Younger than {@code minAge} at {@code now}, or of unknown age. */
        public boolean youngerThan(java.time.Duration minAge, java.time.Instant now) {
            return this.created == null || this.created.isAfter(now.minus(minAge));
        }
    }

    /**
     * The objects OF THIS TENANT that carry {@code job_id} and {@code run_id}: only the types the Role can list.
     * Filtered by {@code tenant_id} on the apiserver side (security review of 2026-11-25): the run namespace is SHARED by
     * all the tenants of a global infrastructure, and {@code clean-tenant} deleted, as "unknown job", the
     * running objects of OTHER tenants. An object without {@code tenant_id} is never listed (hence never deleted).
     * Each object carries its creation date (K4 security review, 2026-11-25): the cleanup ignores recent objects,
     * those of a run whose row is not yet committed ({@code KubernetesJobSchedulerAdapter#cleanTarget}).
     */
    public Flux<RunObject> findResourcesWithLabels(KubernetesClient kubernetesClient, String namespace, String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return Flux.error(new IllegalArgumentException("findResourcesWithLabels: tenant is mandatory"));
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
                    log.error("Can not retrieve Kubernetes resources:", e);
                });
    }
    private Function<HasMetadata, RunObject> runObject(String namespace) {
        return i -> {
            Map<String, String> labels = i.getMetadata().getLabels();
            return new RunObject(namespace, labels.get(JOB_ID), labels.get(RUN_ID), creationTimestamp(i));
        };
    }

    /**
     * The time of the APISERVER (K2/K4 security review, 2026-11-25, minor 2): the {@code Date} header of its response to
     * {@code GET /version} (readable by any authenticated account, whatever the Role; a refusal carries the header too),
     * empty if the apiserver does not respond or if the header is missing or unreadable. BLOCKING (≤ 15 s): through
     * {@code Blocking.call}. It is the clock of the {@code creationTimestamp} values that the apiserver sets, not that
     * of graal-api.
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
            log.warn("Apiserver time unreadable ({})", e.getClass().getSimpleName());
            return java.util.Optional.empty();
        }
    }

    /** A {@code Date} header (RFC 1123), or {@code null}. */
    public static java.time.Instant httpDate(String value) {
        try {
            return java.time.ZonedDateTime.parse(value.strip(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    /** {@code metadata.creationTimestamp} (RFC 3339), or {@code null} if missing or unreadable. */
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
