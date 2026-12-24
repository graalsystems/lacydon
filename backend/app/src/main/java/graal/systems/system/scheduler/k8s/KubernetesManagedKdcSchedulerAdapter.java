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
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The MANAGED Kerberos KDC of a tenant (lot KG1), on the model of {@link KubernetesManagedSqlEngineSchedulerAdapter}: in the
 * namespace of a TRUSTED infrastructure PRIVATE to the tenant, never {@code graal-run}, never the platform's namespace nor
 * {@code kube-*} ({@link RelayedWorkloads#managedRefusal}, the rule of a managed warehouse).
 *
 * <p>Objects, all labelled with the tenant and the KDC, all owned by the Deployment: the Deployment
 * ({@code kdc.deployment.yaml.ftl}, created at ZERO replica and scaled once the NetworkPolicy exists), the NetworkPolicy
 * ({@code kdc.network-policy.yaml.ftl}, no egress), the Secret {@code <name>-root} (key {@code root}: the 64-hex root key
 * the database is derived from) and the Service ({@code kdc.service.yaml.ftl}, 88 TCP/UDP). A failed creation removes what
 * it created, BY NAME (the Role lists no Secret and patches none).</p>
 *
 * <p>A new list of principals is a JSON merge PATCH of the Deployment's pod template (rendered again: environment and the
 * annotation {@value #GENERATION_ANNOTATION}), never a patched Secret: RollingUpdate, maxUnavailable 0, maxSurge 1.</p>
 */
@Slf4j
@org.springframework.stereotype.Service
public class KubernetesManagedKdcSchedulerAdapter implements ManagedKdcSchedulerAdapter {

    /** The feature a missing image names (501). */
    public static final String FEATURE = "kerberos.kdc";
    public static final String GENERATION_ANNOTATION = "graal.systems/kdc-principals";
    /** The membership label of a pod of the tenant allowed to reach THIS KDC ({@code <label>: <name>}). */
    public static final String CLIENT_LABEL = "graal.systems/kerberos-client";
    static final String KDC_ID = "kerberos_kdc_id";
    static final int KDC_PORT = 8888;
    static final String ROOT_KEY = "root";

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final NamespaceUtils namespaceUtils;
    private final RunNetworkPolicies runNetworkPolicies;
    private final String image;

    @Autowired
    public KubernetesManagedKdcSchedulerAdapter(KubernetesClientFactory kubernetesClientFactory,
                                                FreemarkerRenderer freemarkerRenderer,
                                                InfrastructureManagerInputPort infrastructureManagerInputPort,
                                                NamespaceUtils namespaceUtils,
                                                RunNetworkPolicies runNetworkPolicies,
                                                @Value("${graal.kerberos.kdc.image:}") String image) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.freemarkerRenderer = freemarkerRenderer;
        this.infrastructureManagerInputPort = infrastructureManagerInputPort;
        this.namespaceUtils = namespaceUtils;
        this.runNetworkPolicies = runNetworkPolicies;
        this.image = StringUtils.trimToEmpty(image);
    }

    /** The default {@code -maxlife} of the users' principals in the image ({@code graal-kdc.sh}): 8 h. */
    public static final Duration DEFAULT_USER_MAX_LIFE = Duration.ofHours(8);
    /** {@code GRAAL_KDC_USER_MAXLIFE} for the image, or empty: the default of the image (8 h). */
    private String userMaxLife = "";

    /**
     * Review of DK1 (2026-12-06), {@code graal.kerberos.kdc.user-max-life} ({@code
     * GRAAL_KERBEROS_KDC_USER_MAX_LIFE}, PT1H since the second review of DK1, 2026-12-07; PT8H before) : the
     * longest life of a ticket of a USER principal. A TGT issued before a revocation keeps serving until its end
     * (MIT does not read the client again at a TGS-REQ): it is the real delay of a revocation. 5 min to 10 h (the
     * realm's {@code max_life}), whole minutes; anything else refuses to start.
     */
    @Autowired(required = false)
    public void setUserMaxLife(@Value("${graal.kerberos.kdc.user-max-life:PT1H}") Duration value) {
        this.userMaxLife = userMaxLife(value);
    }

    /** The value of {@code GRAAL_KDC_USER_MAXLIFE} ({@code <n>m} or {@code <n>h}), empty for the default 8 h. */
    static String userMaxLife(Duration value) {
        if (value == null || value.equals(DEFAULT_USER_MAX_LIFE)) {
            return "";
        }
        if (value.compareTo(Duration.ofMinutes(5)) < 0 || value.compareTo(Duration.ofHours(10)) > 0
                || value.toSecondsPart() != 0 || value.toNanosPart() != 0) {
            throw new IllegalArgumentException("graal.kerberos.kdc.user-max-life must be whole minutes between PT5M and PT10H, not " + value);
        }
        return value.toMinutesPart() == 0 ? value.toHours() + "h" : value.toMinutes() + "m";
    }

    @Override
    public String unavailable() {
        if (this.image.isEmpty()) {
            return "graal.kerberos.kdc.image is empty";
        }
        if (this.image.chars().anyMatch(c -> c <= ' ')) {
            return "graal.kerberos.kdc.image is not an image reference";
        }
        if (!this.runNetworkPolicies.isEnabled()) {
            // Without NetworkPolicy nothing isolates the KDC: refuse (501) rather than deploy it open.
            return "graal.run.network-policy.enabled is false";
        }
        return null;
    }

    // --- names and model ---------------------------------------------------------------------------------------------

    /** Deployment, Service, NetworkPolicy: {@code kdc-<sig40>}, a letter first (DNS-1035). */
    public static String resourceName(String kdcId) {
        return "kdc-" + graal.systems.core.Utils.sig40(kdcId);
    }

    static String rootSecretName(String kdcId) {
        return resourceName(kdcId) + "-root";
    }

    /** {@code <name>.<namespace>.svc.cluster.local}. */
    public static String host(String kdcId, String namespace) {
        return resourceName(kdcId) + "." + namespace + ".svc.cluster.local";
    }

    /** {@code GRAAL_KDC_PRINCIPALS}: {@code name:kvno} separated by spaces, sorted (same list = same template). */
    static String principals(List<ManagedKdcPrincipal> principals) {
        return principals.stream().map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" "));
    }

    /**
     * The list a KDC serves (lot KG2b): without {@code sso_users}, no user principal — the image refuses a {@code :sso}
     * entry without PKINIT and would never become ready, so the rollout that turns PKINIT off would never end. They come
     * back, unchanged, when it is turned on again.
     */
    static String principals(ManagedKdc kdc, List<ManagedKdcPrincipal> principals) {
        return principals(kdc.isSsoUsers() ? principals
                : principals.stream().filter(p -> !ManagedKdcPrincipal.USER.equals(p.getKind())).toList());
    }

    /** The fingerprint of the realm and the list: the annotation that says which list a pod serves. */
    static String generation(String realm, String principals) {
        return generation(realm, principals, false);
    }

    /**
     * The fingerprint of the realm, the list and PKINIT (lot KG2a): {@code |pkinit} is appended only when it is on, so the
     * fingerprint of a KDC without PKINIT is the one of KG1 (no rollout of an existing KDC at the upgrade).
     */
    static String generation(String realm, String principals, boolean pkinit) {
        return generation(realm, principals, pkinit, "");
    }

    /**
     * Lot KG3: {@code |trusts=<GRAAL_KDC_TRUSTS>} is appended only when the KDC has trusts, so the fingerprint of a KDC
     * without any is the one of KG2 (no rollout of an existing KDC at the upgrade).
     */
    static String generation(String realm, String principals, boolean pkinit, String trusts) {
        return generation(realm, principals, pkinit, trusts, "");
    }

    /**
     * Review of DK1 (2026-12-06): {@code |user-maxlife=<GRAAL_KDC_USER_MAXLIFE>} is appended only when the
     * maximum life of the users' tickets is not the default (8 h), so the fingerprint of every existing KDC is
     * unchanged (no rollout at the upgrade).
     */
    static String generation(String realm, String principals, boolean pkinit, String trusts, String userMaxLife) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((realm + "|" + principals + (pkinit ? "|pkinit" : "")
                            + (trusts == null || trusts.isEmpty() ? "" : "|trusts=" + trusts)
                            + (userMaxLife == null || userMaxLife.isEmpty() ? "" : "|user-maxlife=" + userMaxLife)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The rule of an entry of {@code GRAAL_KDC_TRUSTS}, the image's ({@code PARTNER:in:kvno[:kvno-1]}). */
    private static final java.util.regex.Pattern TRUST_ENTRY =
            java.util.regex.Pattern.compile("^([^:]+):in:([1-9][0-9]{0,5})(:([1-9][0-9]{0,5}))?$");

    /**
     * {@code GRAAL_KDC_TRUSTS} of the KDC (lot KG3), checked again here: an entry outside the image's rule would stop the pod
     * (exit 2) and the rollout would never end — refused before any patch.
     */
    static String trusts(ManagedKdc kdc) {
        String trusts = kdc.getTrustEntries() == null ? "" : kdc.getTrustEntries().trim();
        if (trusts.isEmpty()) {
            return "";
        }
        String[] entries = trusts.split(" ");
        if (entries.length > graal.systems.system.ManagedKdcTrust.MAX_TRUSTS) {
            throw StandardErrorCodes.KERBEROS_TRUST_LIMIT.conflict(graal.systems.system.ManagedKdcTrust.MAX_TRUSTS);
        }
        java.util.Set<String> partners = new java.util.HashSet<>();
        for (String entry : entries) {
            java.util.regex.Matcher m = TRUST_ENTRY.matcher(entry);
            if (!m.matches() || graal.systems.system.KerberosTrusts.partnerProblem(kdc.getRealm(), m.group(1)) != null
                    || !partners.add(m.group(1))
                    || (m.group(4) != null && Integer.parseInt(m.group(4)) != Integer.parseInt(m.group(2)) - 1)) {
                throw StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("a trust entry the KDC would refuse");
            }
        }
        return String.join(" ", java.util.Arrays.stream(entries).sorted().toList());
    }

    static Map<String, String> labels(Tenant tenant, ManagedKdc kdc) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KDC_ID, kdc.getId());
        labels.put("app", resourceName(kdc.getId()));
        return labels;
    }

    Map<String, Object> model(Tenant tenant, ManagedKdc kdc, String namespace, List<ManagedKdcPrincipal> principals) {
        String name = resourceName(kdc.getId());
        String list = principals(kdc, principals);
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("kdc", kdc);
        root.put("name", name);
        root.put("namespace", namespace);
        root.put("image", this.image);
        root.put("replicas", 0);
        root.put("principals", list);
        // Lot KG3: the cross-realm trusts (krbtgt/REALM@PARTNER built by the image, password derived there): no secret.
        String trusts = trusts(kdc);
        root.put("trusts", trusts);
        root.put("generation", generation(kdc.getRealm(), list, kdc.isSsoUsers(), trusts, this.userMaxLife));
        // Review of DK1: the maximum life of the users' tickets, set only when it is not the image's default.
        root.put("userMaxLife", this.userMaxLife);
        // PKINIT in the pod (GRAAL_KDC_PKINIT=1): derived from the root key there, nothing more in the Secret (KdcPkinit).
        root.put("pkinit", kdc.isSsoUsers());
        root.put("generationAnnotation", GENERATION_ANNOTATION);
        root.put("rootSecretName", rootSecretName(kdc.getId()));
        root.put("kdcPort", KDC_PORT);
        root.put("servicePort", ManagedKdc.PORT);
        root.put("clientLabel", CLIENT_LABEL);
        root.put("runLabel", RunNetworkPolicies.RUN_LABEL);
        root.put("runNamespace", this.namespaceUtils.getRunNamespace(tenant));
        root.put("platformNamespace", this.runNetworkPolicies.platformNamespace());
        root.put("platformApiLabels", this.runNetworkPolicies.platformApiLabels());
        return root;
    }

    // --- the port ----------------------------------------------------------------------------------------------------

    private Mono<KubernetesTarget> deployableTarget(Tenant tenant, ManagedKdc kdc) {
        if (StringUtils.isBlank(kdc.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, kdc.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(kdc.getInfrastructureId())))
                .flatMap(infrastructure -> {
                    Optional<InternalException> refused = RelayedWorkloads.managedRefusal(tenant, infrastructure, this.namespaceUtils,
                            RelayedWorkloads.MANAGED_KDC);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    /**
     * The cluster of a KDC already created, with the rule of its creation applied AGAIN before any call: an infrastructure
     * that has since become untrusted, shared or pointed at the run namespace is refused by name.
     */
    private Mono<KubernetesTarget> existingTarget(Tenant tenant, ManagedKdc kdc) {
        if (StringUtils.isBlank(kdc.getInfrastructureId())) {
            return Mono.empty();
        }
        return deployableTarget(tenant, kdc);
    }

    private Mono<KubernetesTarget> reachableTargetOrNothing(Tenant tenant, ManagedKdc kdc, String gesture) {
        return existingTarget(tenant, kdc)
                .onErrorResume(InternalException.class, e -> {
                    log.warn("Managed KDC {}: {} without touching the cluster, infrastructure {} is no longer allowed ({})",
                            kdc.getId(), gesture, kdc.getInfrastructureId(), e.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Void> prepare(Tenant tenant, ManagedKdc kdc) {
        String unavailable = unavailable();
        if (unavailable != null) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        return deployableTarget(tenant, kdc)
                .doOnNext(target -> kdc.setHost(host(kdc.getId(), NamespaceUtils.targetNamespace(target))))
                .then();
    }

    @Override
    public Mono<Void> create(Tenant tenant, ManagedKdc kdc, String root, List<ManagedKdcPrincipal> principals) {
        if (root == null || !root.matches("^[0-9a-f]{64}$")) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("root"));
        }
        if (unavailable() != null) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        return deployableTarget(tenant, kdc)
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    deploy(client, namespace, model(tenant, kdc, namespace, principals), tenant, kdc, root);
                    kdc.setHost(host(kdc.getId(), namespace));
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    /** Deployment at ZERO replica, then what it owns (NetworkPolicy first), then one replica. A failure removes it all. */
    void deploy(KubernetesClient client, String namespace, Map<String, Object> root, Tenant tenant, ManagedKdc kdc, String rootKey) {
        String id = kdc.getId();
        try {
            Deployment deployment = client.apps().deployments().inNamespace(namespace)
                    .load(this.freemarkerRenderer.renderFromTemplate("kdc.deployment.yaml.ftl", root)).item();
            Deployment created = client.apps().deployments().inNamespace(namespace).resource(deployment).create();
            OwnerReference owner = new OwnerReferenceBuilder()
                    .withApiVersion("apps/v1").withKind("Deployment")
                    .withName(created.getMetadata().getName()).withUid(created.getMetadata().getUid()).build();

            NetworkPolicy policy = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("kdc.network-policy.yaml.ftl", root), NetworkPolicy.class);
            policy.getMetadata().setOwnerReferences(List.of(owner));
            client.network().v1().networkPolicies().inNamespace(namespace).resource(policy).create();

            Secret secret = new SecretBuilder()
                    .withNewMetadata()
                    .withName(rootSecretName(id))
                    .withNamespace(namespace)
                    .withLabels(labels(tenant, kdc))
                    .withOwnerReferences(owner)
                    .endMetadata()
                    .withType("Opaque")
                    .withData(Map.of(ROOT_KEY, Base64.getEncoder().encodeToString(rootKey.getBytes(StandardCharsets.US_ASCII))))
                    .build();
            client.secrets().inNamespace(namespace).resource(secret).create();

            Service service = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("kdc.service.yaml.ftl", root), Service.class);
            service.getMetadata().setOwnerReferences(List.of(owner));
            client.services().inNamespace(namespace).resource(service).create();

            scale(client, namespace, id, 1);
        } catch (RuntimeException e) {
            log.error("Managed KDC {}: incomplete deployment, its objects are removed ({})", id, e.getClass().getSimpleName());
            try {
                removeObjects(client, namespace, id);
            } catch (RuntimeException cleanup) {
                log.error("Managed KDC {}: cleanup impossible ({})", id, cleanup.getClass().getSimpleName());
            }
            throw e;
        }
    }

    /** Every object, BY NAME (the Role lists no Secret); absent objects are fine. */
    static void removeObjects(KubernetesClient client, String namespace, String kdcId) {
        client.apps().deployments().inNamespace(namespace).withName(resourceName(kdcId))
                .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
        client.services().inNamespace(namespace).withName(resourceName(kdcId)).delete();
        client.secrets().inNamespace(namespace).withName(rootSecretName(kdcId)).delete();
        client.network().v1().networkPolicies().inNamespace(namespace).withName(resourceName(kdcId)).delete();
    }

    /** {@code spec.replicas} by PATCH (the Role grants patch on deployments, not the scale subresource nor update). */
    static void scale(KubernetesClient client, String namespace, String kdcId, int replicas) {
        client.apps().deployments().inNamespace(namespace).withName(resourceName(kdcId))
                .patch(PatchContext.of(PatchType.JSON_MERGE), "{\"spec\":{\"replicas\":" + replicas + "}}");
    }

    @Override
    public Mono<Void> updatePrincipals(Tenant tenant, ManagedKdc kdc, List<ManagedKdcPrincipal> principals) {
        if (unavailable() != null) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        return existingTarget(tenant, kdc)
                .switchIfEmpty(Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException()))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    Deployment rendered = client.apps().deployments().inNamespace(namespace)
                            .load(this.freemarkerRenderer.renderFromTemplate("kdc.deployment.yaml.ftl", model(tenant, kdc, namespace, principals))).item();
                    Map<String, Object> patch = Map.of("spec", Map.of("template", rendered.getSpec().getTemplate()));
                    Deployment patched = client.apps().deployments().inNamespace(namespace).withName(resourceName(kdc.getId()))
                            .patch(PatchContext.of(PatchType.JSON_MERGE), Serialization.asJson(patch));
                    if (patched == null) {
                        throw StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException();
                    }
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    @Override
    public Mono<Boolean> awaitPrincipals(Tenant tenant, ManagedKdc kdc, List<ManagedKdcPrincipal> principals, Duration timeout) {
        String expected = generation(kdc.getRealm(), principals(kdc, principals), kdc.isSsoUsers(), trusts(kdc), this.userMaxLife);
        return existingTarget(tenant, kdc)
                .switchIfEmpty(Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException()))
                .flatMap(target -> Mono.defer(() -> this.kubernetesClientFactory.usingKubeClient(target, client ->
                                        rolledOut(client.apps().deployments().inNamespace(NamespaceUtils.targetNamespace(target))
                                                .withName(resourceName(kdc.getId())).get(), expected))
                                .subscribeOn(Schedulers.boundedElastic()))
                        .filter(Boolean::booleanValue)
                        .repeatWhenEmpty(repeat -> repeat.delayElements(Duration.ofSeconds(1)))
                        .timeout(timeout, Mono.just(Boolean.FALSE)));
    }

    /**
     * The Deployment serves {@code expected} and nothing else: its template carries the generation, the controller has seen
     * it, every replica is updated and available, and no pod of an older template remains.
     */
    static boolean rolledOut(Deployment deployment, String expected) {
        if (deployment == null || deployment.getSpec() == null || deployment.getStatus() == null) {
            return false;
        }
        Map<String, String> annotations = deployment.getSpec().getTemplate().getMetadata() == null ? null
                : deployment.getSpec().getTemplate().getMetadata().getAnnotations();
        if (annotations == null || !expected.equals(annotations.get(GENERATION_ANNOTATION))) {
            return false;
        }
        var status = deployment.getStatus();
        long generation = deployment.getMetadata().getGeneration() == null ? 0 : deployment.getMetadata().getGeneration();
        long observed = status.getObservedGeneration() == null ? -1 : status.getObservedGeneration();
        int wanted = deployment.getSpec().getReplicas() == null ? 1 : deployment.getSpec().getReplicas();
        int updated = status.getUpdatedReplicas() == null ? 0 : status.getUpdatedReplicas();
        int available = status.getAvailableReplicas() == null ? 0 : status.getAvailableReplicas();
        int total = status.getReplicas() == null ? 0 : status.getReplicas();
        return observed >= generation && wanted > 0 && updated == wanted && available >= wanted && total == wanted;
    }

    @Override
    public Mono<Void> delete(Tenant tenant, ManagedKdc kdc) {
        return reachableTargetOrNothing(tenant, kdc, "suppression")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    removeObjects(client, NamespaceUtils.targetNamespace(target), kdc.getId());
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    @Override
    public Mono<ManagedKdc> locate(Tenant tenant, ManagedKdc kdc) {
        return reachableTargetOrNothing(tenant, kdc, "location")
                .map(target -> {
                    kdc.setHost(host(kdc.getId(), NamespaceUtils.targetNamespace(target)));
                    return kdc;
                });
    }

    /**
     * The KKDCP relay (lot KG2c) connects to {@code kdc-<sig40>.<namespace>.svc.cluster.local:88} — the Service of THIS KDC,
     * the name computed from its id and the namespace of its infrastructure, the rule of its creation applied again. Only on
     * graal-api's own cluster ({@link KubernetesClientFactory#isPlatformCluster}): elsewhere the name would be resolved by
     * the wrong DNS. Empty otherwise (the relay answers as for an unknown proxy).
     */
    @Override
    public Mono<KdcAddress> relayAddress(Tenant tenant, ManagedKdc kdc) {
        if (unavailable() != null) {
            return Mono.empty();
        }
        return reachableTargetOrNothing(tenant, kdc, "KKDCP relay")
                .filter(target -> {
                    boolean own = this.kubernetesClientFactory.isPlatformCluster(target);
                    if (!own) {
                        log.warn("Managed KDC {}: KKDCP relay refused, infrastructure {} is not on graal-api's cluster",
                                kdc.getId(), kdc.getInfrastructureId());
                    }
                    return own;
                })
                .map(target -> new KdcAddress(host(kdc.getId(), NamespaceUtils.targetNamespace(target)), ManagedKdc.PORT));
    }

    @Override
    public Mono<ManagedKdc> describe(Tenant tenant, ManagedKdc kdc) {
        return reachableTargetOrNothing(tenant, kdc, "state")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    kdc.setHost(host(kdc.getId(), namespace));
                    Deployment deployment = client.apps().deployments().inNamespace(namespace).withName(resourceName(kdc.getId())).get();
                    if (deployment == null) {
                        kdc.setState(ManagedKdc.UNKNOWN);
                        return kdc;
                    }
                    Map<String, String> selector = new LinkedHashMap<>();
                    selector.put("app", resourceName(kdc.getId()));
                    List<Pod> pods = client.pods().inNamespace(namespace).withLabels(selector).list().getItems();
                    kdc.setState(KubernetesManagedSqlEngineSchedulerAdapter.status(deployment, pods));
                    return kdc;
                }).subscribeOn(Schedulers.boundedElastic()))
                .defaultIfEmpty(kdc)
                .map(k -> {
                    if (k.getState() == null) {
                        k.setState(ManagedKdc.UNKNOWN);
                    }
                    return k;
                });
    }
}
