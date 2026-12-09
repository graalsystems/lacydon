package graal.systems.system.domain;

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
import graal.systems.system.adapter.InfrastructureAccessCheckAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureTenantConfigurationRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.ByteCapacity;
import graal.systems.core.KubeconfigPolicy;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.k8s.KubeconfigServerPolicy;
import graal.systems.k8s.NamespaceUtils;
import org.apache.commons.lang3.StringUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;


@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class InfrastructureManager implements InfrastructureManagerInputPort {

    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;

    private final InfrastructureTenantConfigurationRepositoryAdapter infrastructureTenantConfigurationRepositoryAdapter;
    private final List<RemoteTargetEndpoint> remoteTargetEndpoints;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final SearchOperationAdapter searchOperationAdapter;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;

    @PostConstruct
    public void init() {
        log.info("Using {} remote target endpoints: {}", this.remoteTargetEndpoints.size(), this.remoteTargetEndpoints);
    }

    /** Raison du 403 quand un non-administrateur de plateforme touche à la cible d'une infrastructure PARTAGÉE. */
    public static final String KUBECONFIG_PLATFORM_ADMIN_ONLY = "KUBECONFIG_PLATFORM_ADMIN_ONLY";

    /** Raison du 403 quand ni l'administrateur de la plateforme ni celui du locataire ne touche au kubeconfig. */
    public static final String KUBECONFIG_TENANT_ADMIN_ONLY = "KUBECONFIG_TENANT_ADMIN_ONLY";

    /** Raison du 403 : {@code ?skip_check=true} est réservé à l'administrateur de la plateforme. */
    public static final String SKIP_CHECK_PLATFORM_ADMIN_ONLY = "SKIP_CHECK_PLATFORM_ADMIN_ONLY";

    /**
     * Les droits du kubeconfig dans le namespace (2026-10-23). Facultatif : les tests construisent ce
     * gestionnaire à la main ; dans l'application, l'ordonnanceur Kubernetes le fournit, ou le bouchon
     * 501 de {@code DisabledModulePorts} si son module est coupé.
     */
    private InfrastructureAccessCheckAdapter infrastructureAccessCheckAdapter;

    /** Les adresses d'apiserver permises à un administrateur de locataire. Défaut : sans liste blanche. */
    private KubeconfigServerPolicy kubeconfigServerPolicy = KubeconfigServerPolicy.closed();

    @Autowired(required = false)
    public void setInfrastructureAccessCheckAdapter(InfrastructureAccessCheckAdapter infrastructureAccessCheckAdapter) {
        this.infrastructureAccessCheckAdapter = infrastructureAccessCheckAdapter;
    }

    @Autowired(required = false)
    public void setKubeconfigServerPolicy(KubeconfigServerPolicy kubeconfigServerPolicy) {
        this.kubeconfigServerPolicy = kubeconfigServerPolicy;
    }

    private static KubernetesTarget kubernetesOf(Infrastructure infrastructure) {
        return infrastructure != null && infrastructure.getTarget() instanceof KubernetesTarget k ? k : null;
    }

    private static boolean kubeconfigMode(KubernetesTarget target) {
        return "kubeconfig".equalsIgnoreCase(StringUtils.trimToEmpty(target.getMode()));
    }

    /** Le contexte nommé, ou {@code null} : {@code default}, vide, ou hors mode kubeconfig (sans objet, ignoré). */
    private static String contextOf(KubernetesTarget target) {
        if (!kubeconfigMode(target)) {
            return null;
        }
        String context = StringUtils.trimToNull(target.getContext());
        return context == null || KubeconfigPolicy.DEFAULT_CONTEXT.equals(context) ? null : context;
    }

    private static ResponseStatusException forbidden(String reason, String message) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, reason + ": " + message);
    }

    /** Ce qui change dans la cible Kubernetes, du point de vue des droits. */
    record TargetChange(boolean kubeconfig, boolean namespace, boolean context, boolean mode) {

        boolean any() {
            return this.kubeconfig || this.namespace || this.context || this.mode;
        }

        static TargetChange of(KubernetesTarget before, KubernetesTarget after) {
            if (before == null) {
                return new TargetChange(after.getKubeconfig() != null, NamespaceUtils.targetNamespace(after) != null,
                        contextOf(after) != null, false);
            }
            return new TargetChange(
                    after.getKubeconfig() != null && !Objects.equals(before.getKubeconfig(), after.getKubeconfig()),
                    !Objects.equals(NamespaceUtils.targetNamespace(before), NamespaceUtils.targetNamespace(after)),
                    !Objects.equals(contextOf(before), contextOf(after)),
                    !StringUtils.equalsIgnoreCase(StringUtils.trimToEmpty(before.getMode()), StringUtils.trimToEmpty(after.getMode())));
        }
    }

    /**
     * Qui peut écrire la cible Kubernetes d'une infrastructure, et avec quoi (R0.4 du 2026-09-28, revue
     * RT-02, règle du 2026-10-23). Rien ne change dans la cible : aucun contrôle de plus.
     *
     * <ol>
     *   <li>le namespace est un label DNS-1123 (400 {@code INFRASTRUCTURE_NAMESPACE_INVALID}) ;</li>
     *   <li>l'administrateur de la PLATEFORME écrit toute cible ;</li>
     *   <li>un administrateur de locataire ({@code TENANT_ADMIN}) n'écrit que la cible d'une
     *       infrastructure PRIVÉE de son locataire (403 {@code KUBECONFIG_PLATFORM_ADMIN_ONLY} pour une
     *       partagée : son kubeconfig ferait agir graal-api pour tous les locataires), et seulement vers un
     *       apiserver public ou de la liste blanche ({@link KubeconfigServerPolicy}, 400
     *       {@code KUBECONFIG_SERVER_NOT_ALLOWED}) — règle rejouée sur le kubeconfig EN PLACE quand il ne
     *       change que le namespace ou le contexte : des identifiants posés par la plateforme ne se
     *       redirigent pas vers un autre namespace. Il ne pointe jamais l'identité de graal-api elle-même
     *       (mode {@code in-cluster}) vers un autre namespace (403) ; tout autre membre : 403
     *       {@code KUBECONFIG_TENANT_ADMIN_ONLY} ;</li>
     *   <li>le kubeconfig suit {@link KubeconfigPolicy} (400 {@code INVALID_KUBECONFIG}) et son contexte
     *       nommé y est déclaré ;</li>
     *   <li>ses droits dans le namespace sont vérifiés ({@link InfrastructureAccessCheckAdapter}) : 400
     *       {@code KUBECONFIG_UNREACHABLE} ou {@code KUBECONFIG_INSUFFICIENT_RIGHTS} — sauf
     *       {@code skipCheck}, réservé à l'administrateur de la plateforme (403 sinon).</li>
     * </ol>
     */
    Mono<Void> checkTargetWrite(Tenant tenant, Infrastructure old, Infrastructure updated, boolean creating, boolean skipCheck) {
        KubernetesTarget after = kubernetesOf(updated);
        TargetChange change = after == null ? new TargetChange(false, false, false, false) : TargetChange.of(kubernetesOf(old), after);
        // `trusted` ne vient JAMAIS du corps (mixin en lecture seule) : celui de la ligne, ou vrai à la création.
        boolean trustedBefore = creating || old == null || old.isTrusted();
        if (updated != null) {
            updated.setTrusted(trustedBefore);
        }
        if (after != null) {
            after.setUntrusted(!trustedBefore);
        }
        if (!skipCheck && !change.any()) {
            return Mono.empty();
        }
        return this.rbacService.isPlatformAdministrator()
                .flatMap(platform -> {
                    if (skipCheck && !Boolean.TRUE.equals(platform)) {
                        return Mono.error(forbidden(SKIP_CHECK_PLATFORM_ADMIN_ONLY, "only the platform administrator can skip the kubeconfig check"));
                    }
                    if (!change.any()) {
                        return Mono.<Void>empty();
                    }
                    boolean tenantAdministrator = !Boolean.TRUE.equals(platform);
                    // Revue du 2026-10-24 (ADR 0025) : par un administrateur de locataire, la cible vise un cluster
                    // qu'il contrôle — aucun secret n'y partira, et son client épinglera l'adresse validée.
                    // Contre-revue (A) : la plateforme ne rend la confiance que si ELLE fournit les identifiants
                    // (un kubeconfig dans la requête) ou l'identité de graal-api (in-cluster, frompod) ; changer
                    // seulement le namespace, le contexte ou le mode garde le kubeconfig du locataire, et la valeur d'avant.
                    // Vérification finale (1) : hors du mode kubeconfig, quel que soit l'auteur, le kubeconfig que la
                    // requête ne fournit pas est retiré — sinon un aller-retour de mode (in-cluster, puis kubeconfig sans
                    // en donner) ramènerait, de confiance, le kubeconfig du locataire resté en base.
                    if (!kubeconfigMode(after) && !change.kubeconfig() && after.getKubeconfig() != null) {
                        log.info("Infrastructure {} : passage hors du mode kubeconfig, le kubeconfig en place est retiré", old == null ? "(nouvelle)" : old.getId());
                        after.setKubeconfig(null);
                    }
                    KubernetesTarget before = kubernetesOf(old);
                    boolean sameKubeconfigBefore = before != null && kubeconfigMode(before)
                            && Objects.equals(before.getKubeconfig(), after.getKubeconfig());
                    // En mode kubeconfig, la confiance ne vient que de la plateforme : le kubeconfig fourni dans la
                    // requête, ou celui d'avant inchangé d'une cible déjà de confiance en mode kubeconfig. Hors de ce
                    // mode, l'identité de graal-api (in-cluster, frompod) — par la plateforme seulement.
                    boolean trusted = !tenantAdministrator && (kubeconfigMode(after)
                            ? creating || change.kubeconfig() || (trustedBefore && sameKubeconfigBefore)
                            : true);
                    updated.setTrusted(trusted);
                    after.setUntrusted(!trusted);
                    Mono<Void> rights = tenantAdministrator ? tenantAdministratorMayWrite(tenant, old, after, change, creating) : Mono.empty();
                    // Le droit AVANT la validation (RightBeforeValidationTest) : un refus ne dit rien du corps.
                    return rights
                            .then(Mono.defer(() -> {
                                // Contre-revue (B) : des identifiants de la PLATEFORME ne survivent jamais au passage en
                                // non fiable — sinon, en deux PATCH (mode in-cluster, puis retour en kubeconfig dans un
                                // autre namespace), le kubeconfig renvoyé intact par le JSON Patch serait redirigé.
                                if (tenantAdministrator && trustedBefore && !creating && !change.kubeconfig() && after.getKubeconfig() != null) {
                                    log.info("Infrastructure {} : cible écrite par un administrateur de locataire sans kubeconfig, celui de la plateforme est retiré", old.getId());
                                    after.setKubeconfig(null);
                                }
                                return Mono.<Void>empty();
                            }))
                            .then(Mono.defer(() -> creating ? Mono.<Void>empty() : notInUse(old, after, change, tenantAdministrator && trustedBefore)))
                            .then(Mono.defer(() -> validNamespace(after)))
                            .then(Mono.defer(() -> kubeconfigContent(after, change, tenantAdministrator)))
                            .then(Mono.defer(() -> skipCheck ? Mono.<Void>empty() : accessCheck(tenant, after)));
                });
    }

    /**
     * Contre-revue (D) : la cible d'une infrastructure qui porte des espaces, endpoints, flux ou entrepôts ne
     * change pas de cluster ni de namespace (409 {@code INFRASTRUCTURE_TARGET_IN_USE}) — leurs objets restent
     * sur l'ancien, et la suite (envoi de fichier, arrêt, suppression) partirait vers le nouveau. Un kubeconfig
     * renouvelé pour les MÊMES clusters (même apiserver, même autorité) passe : c'est une rotation de jeton.
     * Une cible qui perd la confiance (écrite par un administrateur de locataire) est un déplacement.
     */
    private Mono<Void> notInUse(Infrastructure old, KubernetesTarget after, TargetChange change, boolean losesTrust) {
        KubernetesTarget before = kubernetesOf(old);
        // Vérification finale (3) : une perte de confiance compte comme un déplacement — les charges servies ne
        // tournent pas sur un cluster non fiable.
        boolean moves = losesTrust || change.namespace() || change.context() || change.mode()
                || (change.kubeconfig() && (before == null || !KubeconfigPolicy.sameClusters(before.getKubeconfig(), after.getKubeconfig())));
        if (!moves || old == null || old.getId() == null) {
            return Mono.empty();
        }
        return this.infrastructureRepositoryAdapter.countWorkloads(old.getId())
                .defaultIfEmpty(0L)
                .flatMap(count -> count > 0
                        ? Mono.<Void>error(StandardErrorCodes.INFRASTRUCTURE_TARGET_IN_USE.conflict(old.getId(), count))
                        : Mono.<Void>empty());
    }

    /** Le namespace de la cible : vide = aucun (posé à {@code null}), sinon un label DNS-1123 (400 nommé). */
    private static Mono<Void> validNamespace(KubernetesTarget after) {
        if (after == null || after.getNamespace() == null) {
            return Mono.empty();
        }
        String namespace = after.getNamespace().trim();
        if (namespace.isEmpty()) {
            after.setNamespace(null);
        } else if (!NamespaceUtils.isValidNamespace(namespace)) {
            return Mono.error(StandardErrorCodes.INFRASTRUCTURE_NAMESPACE_INVALID.wrapAsException(StringUtils.abbreviate(namespace, 80)));
        } else {
            after.setNamespace(namespace);
        }
        return Mono.empty();
    }

    private Mono<Void> tenantAdministratorMayWrite(Tenant tenant, Infrastructure old, KubernetesTarget after, TargetChange change, boolean creating) {
        // Une création par un non-administrateur de plateforme est TOUJOURS privée (createLocalInfrastructure).
        Mono<Boolean> owned = creating ? Mono.just(true)
                : Mono.justOrEmpty(old == null ? null : old.getId())
                .flatMap(this.infrastructureRepositoryAdapter::findOwnerTenantId)
                .map(owner -> tenant.getId().equals(owner))
                .defaultIfEmpty(false);
        return owned.flatMap(own -> {
            if (!own) {
                return Mono.error(forbidden(KUBECONFIG_PLATFORM_ADMIN_ONLY,
                        "only the platform administrator can change the Kubernetes target of a shared infrastructure"));
            }
            return this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN)
                    .flatMap(admin -> {
                        if (!Boolean.TRUE.equals(admin)) {
                            return Mono.error(forbidden(KUBECONFIG_TENANT_ADMIN_ONLY,
                                    "only the platform administrator or the tenant administrator can set an infrastructure kubeconfig"));
                        }
                        if (!kubeconfigMode(after) && NamespaceUtils.targetNamespace(after) != null) {
                            return Mono.error(forbidden(KUBECONFIG_PLATFORM_ADMIN_ONLY,
                                    "only the platform administrator can point the identity of graal-api itself (mode " + after.getMode() + ") at another namespace"));
                        }
                        // Revue du 2026-10-24, point 6 : des identifiants posés par la PLATEFORME ne se redirigent pas
                        // vers un autre namespace ou contexte ; le locataire envoie SON kubeconfig dans la même requête.
                        KubernetesTarget before = kubernetesOf(old);
                        if (!creating && old.isTrusted() && before != null && before.getKubeconfig() != null && kubeconfigMode(after)
                                && !change.kubeconfig() && (change.namespace() || change.context())) {
                            return Mono.error(StandardErrorCodes.KUBECONFIG_REQUIRED.wrapAsException(
                                    change.namespace() ? "namespace" : "context", old.getId()));
                        }
                        return Mono.<Void>empty();
                    });
        });
    }

    private Mono<Void> kubeconfigContent(KubernetesTarget after, TargetChange change, boolean tenantAdministrator) {
        if (!kubeconfigMode(after) || after.getKubeconfig() == null) {
            return Mono.empty();
        }
        Optional<String> violation = KubeconfigPolicy.violation(after.getKubeconfig());
        if (violation.isPresent()) {
            return Mono.error(StandardErrorCodes.INVALID_KUBECONFIG.wrapAsException(violation.get()));
        }
        String content = KubeconfigPolicy.content(after.getKubeconfig());
        if (change.kubeconfig() || change.context()) {
            try {
                KubeconfigPolicy.withContext(content, after.getContext());
            } catch (IllegalArgumentException e) {
                return Mono.error(StandardErrorCodes.INVALID_KUBECONFIG.wrapAsException(e.getMessage()));
            }
        }
        if (tenantAdministrator) {
            Optional<KubeconfigServerPolicy.Refusal> refusal = this.kubeconfigServerPolicy.violation(content);
            if (refusal.isPresent()) {
                return Mono.error(StandardErrorCodes.KUBECONFIG_SERVER_NOT_ALLOWED.wrapAsException(
                        StringUtils.abbreviate(refusal.get().server(), 200), refusal.get().reason()));
            }
        }
        return Mono.empty();
    }

    private Mono<Void> accessCheck(Tenant tenant, KubernetesTarget target) {
        if (this.infrastructureAccessCheckAdapter == null) {
            log.warn("Aucune vérification des droits du kubeconfig dans ce contexte (pas d'ordonnanceur Kubernetes)");
            return Mono.empty();
        }
        return this.infrastructureAccessCheckAdapter.check(tenant, target)
                .flatMap(result -> result.ready() ? Mono.<Void>empty()
                        : Mono.<Void>error(StandardErrorCodes.KUBECONFIG_INSUFFICIENT_RIGHTS.wrapAsException(
                        result.namespace(), String.join(", ", result.missing()))));
    }

    /**
     * {@code POST /infrastructures/{id}/check}. Revue du 2026-10-24 : l'infrastructure est cherchée D'ABORD
     * (vide = 404, sans dire si l'identifiant existe chez un autre locataire), puis le droit. Qui peut la
     * modifier : la plateforme ; sinon le droit d'édition sur une infrastructure PRIVÉE du locataire, dont la
     * cible est un kubeconfig — l'identité de graal-api elle-même (in-cluster, frompod) et l'apiserver de la
     * plateforme ne se sondent pas par un locataire (403).
     */
    @Override
    public Mono<InfrastructureCheck> checkInfrastructure(Tenant tenant, String id) {
        return isAdmin().flatMap(platform -> this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id)
                .flatMap(infrastructure -> {
                    Mono<Infrastructure> allowed = Boolean.TRUE.equals(platform) ? Mono.just(infrastructure)
                            : this.rbacService.doIfPermission(tenant, CommonActions.INFRASTRUCTURE, id, CommonActions.INFRASTRUCTURE_EDIT,
                            Mono.defer(() -> this.infrastructureRepositoryAdapter.findOwnerTenantId(id))
                                    .defaultIfEmpty("")
                                    .flatMap(owner -> {
                                        if (!tenant.getId().equals(owner)) {
                                            return Mono.error(forbidden(KUBECONFIG_PLATFORM_ADMIN_ONLY,
                                                    "only the platform administrator can check a shared infrastructure"));
                                        }
                                        KubernetesTarget target = kubernetesOf(infrastructure);
                                        if (target != null && !kubeconfigMode(target)) {
                                            return Mono.error(forbidden(KUBECONFIG_PLATFORM_ADMIN_ONLY,
                                                    "only the platform administrator can check the identity of graal-api itself (mode " + target.getMode() + ")"));
                                        }
                                        return Mono.just(infrastructure);
                                    }));
                    return allowed.flatMap(found -> {
                        KubernetesTarget target = kubernetesOf(found);
                        if (target == null) {
                            return Mono.error(StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                        }
                        if (this.infrastructureAccessCheckAdapter == null) {
                            return Mono.error(new IllegalStateException("no InfrastructureAccessCheckAdapter"));
                        }
                        target.setUntrusted(!found.isTrusted());
                        return this.infrastructureAccessCheckAdapter.check(tenant, target);
                    });
                }));
    }

    @Override
    public Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure oldInfrastructure, Infrastructure newInfrastructure, boolean skipCheck) {
        return checkTargetWrite(tenant, oldInfrastructure, newInfrastructure, false, skipCheck)
                .then(isAdmin())
                .flatMap(isAdmin -> isAdmin ?
                        // La plateforme écrit la ligne là où elle est : globale, ou privée au locataire (writeTenant).
                        writeTenant(tenant, oldInfrastructure.getId()).flatMap(owner ->
                                this.infrastructureRepositoryAdapter.updateInfrastructure(owner.orElse(null), newInfrastructure)) :
                        // else update local infrastructure for tenant, if permission are valid
                        this.rbacService.doIfPermission(tenant, CommonActions.INFRASTRUCTURE, oldInfrastructure.getId(), CommonActions.INFRASTRUCTURE_EDIT,
                                this.infrastructureRepositoryAdapter.updateInfrastructure(tenant, newInfrastructure)
                        ));
    }

    @Override
    public Mono<TargetInfo> findCapacityByInfrastructureById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.INFRASTRUCTURE, id, CommonActions.INFRASTRUCTURE_READ,
                this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id)
                        .flatMap(i -> this.remoteTargetEndpoints.stream()
                                .filter(e -> e.isSupported(tenant, i))
                                .findFirst()
                                .orElseThrow(() -> {
                                    log.error("Infrastructure {}/{} is not supported", i.getId(), i.getName());
                                    return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                                })
                                .getTargetInfo(tenant, i)
                        )
        );
    }

    @Override
    public Mono<Infrastructure> deleteInfrastructureById(Tenant tenant, String id) {
        // Une globale ne se supprime que par la plateforme (dépôt sans locataire) ; un locataire ne
        // supprime que ses lignes privées. Aucune ligne supprimée = vide = 404, jamais un 202 muet.
        return isAdmin().flatMap(platform -> this.rbacService.doIfPermission(tenant, CommonActions.INFRASTRUCTURE, id, CommonActions.INFRASTRUCTURE_DELETE,
                this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id)
                        // Workspaces, endpoints, streams and warehouses (managed databases included) live on this
                        // infrastructure: deleting it would orphan their cluster objects (and the volumes).
                        .flatMap(infrastructure -> this.infrastructureRepositoryAdapter.countWorkloads(infrastructure.getId())
                                .defaultIfEmpty(0L)
                                .flatMap(count -> count > 0
                                        ? Mono.<Infrastructure>error(StandardErrorCodes.INFRASTRUCTURE_TARGET_IN_USE.conflict(infrastructure.getId(), count))
                                        : (platform ? writeTenant(tenant, infrastructure.getId()) : Mono.just(Optional.of(tenant)))
                                        .flatMap(owner -> this.infrastructureRepositoryAdapter.deleteInfrastructure(owner.orElse(null), infrastructure))
                                        .flatMap(deleted -> deleted ? Mono.just(infrastructure) : Mono.<Infrastructure>empty())))
        ))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.INFRASTRUCTURE, deleted.getId()).thenReturn(deleted));
    }


    @Override
    public Mono<Long> deletePrivateInfrastructuresOfTenant(Tenant tenant) {
        // Le droit est celui de la suppression du locataire (plateforme), déjà décidé par l'appelant. Le filtre
        // `PRIVATE_TYPE` écarte les globales que la lecture rend aussi ; l'écriture sous `tenant` les exclut de toute façon.
        return this.infrastructureRepositoryAdapter.findInfrastructures(tenant)
                .filter(infrastructure -> PRIVATE_TYPE.equals(infrastructure.getType()))
                .concatMap(infrastructure -> this.infrastructureRepositoryAdapter.deleteInfrastructure(tenant, infrastructure)
                        .filter(Boolean::booleanValue)
                        .flatMap(deleted -> this.searchOperationAdapter.delete(tenant, infrastructure).onErrorResume(e -> Mono.empty()).thenReturn(1L)))
                .reduce(0L, Long::sum);
    }

    @Override
    public Mono<TargetInfo> getSummaryInfo(Tenant tenant) {
        return this.infrastructureRepositoryAdapter.findInfrastructures(tenant)
//                .filterWhen(i -> this.rbacService.hasAction(tenant, i, CommonActions.INFRASTRUCTURE_READ))
                .flatMap(i -> this.remoteTargetEndpoints.stream()
                        .filter(e -> e.isSupported(tenant, i))
                        .findFirst()
                        .orElseThrow(() -> StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException())
                        .getTargetInfo(tenant, i)
                        .onErrorContinue((error, r) -> {
                            log.warn("Can not get infrastructure info {} ({}) on {}", i.getId(), i.getName(), tenant.getId(), error);
                        })
                )
                .reduce((t1, t2) -> {
                    TargetInfo targetInfo = new TargetInfo();
                    targetInfo.setTotalCpus(new Capacity(
                            t1.getTotalCpus().getMin() + t2.getTotalCpus().getMin(),
                            t1.getTotalCpus().getMax() + t2.getTotalCpus().getMax(),
                            t1.getTotalCpus().getCurrent() + t2.getTotalCpus().getCurrent()
                    ));
                    targetInfo.setTotalNodes(new Capacity(
                            t1.getTotalNodes().getMin() + t2.getTotalNodes().getMin(),
                            t1.getTotalNodes().getMax() + t2.getTotalNodes().getMax(),
                            t1.getTotalNodes().getCurrent() + t2.getTotalNodes().getCurrent()
                    ));
                    targetInfo.setTotalMemory(new ByteCapacity(
                            DataSize.ofBytes(t1.getTotalMemory().getMin().toBytes() + t2.getTotalMemory().getMin().toBytes()),
                            DataSize.ofBytes(t1.getTotalMemory().getMax().toBytes() + t2.getTotalMemory().getMax().toBytes()),
                            DataSize.ofBytes(t1.getTotalMemory().getCurrent().toBytes() + t2.getTotalMemory().getCurrent().toBytes())
                    ));
                    List<String> zones = new ArrayList<>();
                    zones.addAll(t1.getAvailabilityZones());
                    zones.addAll(t2.getAvailabilityZones());
                    targetInfo.setAvailabilityZones(zones);
                    return targetInfo;
                });
    }

    /**
     * Le locataire sous lequel la PLATEFORME écrit une ligne : vide pour une globale, le locataire de la requête
     * pour une infrastructure qui lui est privée — celles que pose {@code private_tenant_id}
     * ({@link #createPrivateInfrastructure}). Avant (2026-11-03, mesuré sur dev et prod), la plateforme écrivait
     * toujours sous le périmètre des globales : {@code DELETE} d'une infrastructure privée rendait 404, et la
     * ligne — son kubeconfig scellé compris — survivait à la suppression du locataire. Le périmètre de lecture
     * ({@code findInfrastructureById}) a déjà écarté les lignes privées d'un AUTRE locataire.
     */
    private Mono<Optional<Tenant>> writeTenant(Tenant tenant, String id) {
        return this.infrastructureRepositoryAdapter.findOwnerTenantId(id)
                .defaultIfEmpty("")
                .map(owner -> tenant != null && owner.equals(tenant.getId()) ? Optional.of(tenant) : Optional.<Tenant>empty());
    }

    /**
     * L'administrateur de la PLATEFORME, seul à écrire les infrastructures globales (2026-10-03). Avant :
     * tout jeton émis par le realm {@code admin} — une Application, un client sans {@code platform-admin} —,
     * la même faiblesse que celle relevée sur le catalogue des runtimes (dette 52).
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure, boolean skipCheck) {
        return checkTargetWrite(tenant, null, infrastructure, true, skipCheck)
                .then(isAdmin())
                .flatMap(isAdmin -> isAdmin ?
                        // if admin, create global infrastructure
                        createGlobalInfrastructure(infrastructure) :
                        // else create local infrastructure
                        createLocalInfrastructure(tenant, infrastructure));
    }

    public static final String PRIVATE_TENANT_PLATFORM_ADMIN_ONLY = "PRIVATE_TENANT_PLATFORM_ADMIN_ONLY";

    @Override
    public Mono<Infrastructure> createPrivateInfrastructure(Tenant tenant, Tenant owner, Infrastructure infrastructure, boolean skipCheck) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.error(forbidden(PRIVATE_TENANT_PLATFORM_ADMIN_ONLY, "only the platform administrator can create an infrastructure private to a tenant"));
            }
            // Written by the platform administrator: trusted is computed there, never read from the body.
            return checkTargetWrite(tenant, null, infrastructure, true, skipCheck).then(Mono.defer(() -> {
                Instant now = this.instantFactory.now();
                infrastructure.setUpdated(now);
                infrastructure.setCreated(now);
                infrastructure.setId(UUID.randomUUID().toString());
                infrastructure.setType(PRIVATE_TYPE);
                return this.infrastructureRepositoryAdapter.createInfrastructure(owner, infrastructure)
                        .flatMap(p -> this.searchOperationAdapter.save(owner, p).thenReturn(p));
            }));
        });
    }

    static final String PRIVATE_TYPE = "private";

    private Mono<Infrastructure> createLocalInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.INFRASTRUCTURES_MAX, 1)
                        .flatMap(b -> {
                            if (b.getT1()) {
                                Instant now = this.instantFactory.now();
                                infrastructure.setUpdated(now);
                                infrastructure.setCreated(now);
                                infrastructure.setId(UUID.randomUUID().toString());
                                // Une infrastructure de locataire n'est lue et écrite que comme `private`
                                // (R2dbcInfrastructureRepositoryAdapterImpl) : tout autre type la rendait
                                // invisible à son propre locataire, une ligne fantôme (2026-10-03).
                                infrastructure.setType(PRIVATE_TYPE);
                                return this.infrastructureRepositoryAdapter.createInfrastructure(tenant, infrastructure)
                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                        .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.INFRASTRUCTURES_MAX, 1).thenReturn(p));
                            }
                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("infrastructures", b.getT2(), b.getT3(), b.getT4()));
                        })
                        .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.INFRASTRUCTURE_OWNER, CommonActions.INFRASTRUCTURE, p.getId()).thenReturn(p)));
    }

    private Mono<Infrastructure> createGlobalInfrastructure(Infrastructure infrastructure) {
        Instant now = this.instantFactory.now();
        infrastructure.setUpdated(now);
        infrastructure.setCreated(now);
        if (infrastructure.getId() == null) {
            infrastructure.setId(UUID.randomUUID().toString());
        }
        return this.infrastructureRepositoryAdapter.createInfrastructure(null, infrastructure);
    }

    @Override
    public Flux<Infrastructure> findInfrastructures(Tenant tenant) {
        return this.infrastructureRepositoryAdapter.findInfrastructures(tenant)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.INFRASTRUCTURE_READ));
    }

    @Override
    public Mono<Infrastructure> findInfrastructureById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.INFRASTRUCTURE, id, CommonActions.INFRASTRUCTURE_READ,
                this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id));
    }
}
