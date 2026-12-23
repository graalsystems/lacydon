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

    /** Reason for the 403 when a non-platform-administrator touches the target of a SHARED infrastructure. */
    public static final String KUBECONFIG_PLATFORM_ADMIN_ONLY = "KUBECONFIG_PLATFORM_ADMIN_ONLY";

    /** Reason for the 403 when neither the platform administrator nor the tenant's touches the kubeconfig. */
    public static final String KUBECONFIG_TENANT_ADMIN_ONLY = "KUBECONFIG_TENANT_ADMIN_ONLY";

    /** Reason for the 403: {@code ?skip_check=true} is reserved to the platform administrator. */
    public static final String SKIP_CHECK_PLATFORM_ADMIN_ONLY = "SKIP_CHECK_PLATFORM_ADMIN_ONLY";

    /**
     * The kubeconfig's permissions in the namespace (2026-10-23). Optional: the tests build this
     * manager by hand; in the application, the Kubernetes scheduler provides it, or the 501
     * stub of {@code DisabledModulePorts} if its module is disabled.
     */
    private InfrastructureAccessCheckAdapter infrastructureAccessCheckAdapter;

    /** The apiserver addresses allowed to a tenant administrator. Default: without an allowlist. */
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

    /** The named context, or {@code null}: {@code default}, empty, or outside kubeconfig mode (irrelevant, ignored). */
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

    /** What changes in the Kubernetes target, from the point of view of permissions. */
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
     * Who may write an infrastructure's Kubernetes target, and with what (R0.4 of 2026-09-28, review
     * RT-02, rule of 2026-10-23). Nothing changes in the target: no additional check.
     *
     * <ol>
     *   <li>the namespace is a DNS-1123 label (400 {@code INFRASTRUCTURE_NAMESPACE_INVALID});</li>
     *   <li>the PLATFORM administrator writes any target;</li>
     *   <li>a tenant administrator ({@code TENANT_ADMIN}) writes only the target of a
     *       PRIVATE infrastructure of their tenant (403 {@code KUBECONFIG_PLATFORM_ADMIN_ONLY} for a
     *       shared one: its kubeconfig would make graal-api act for all tenants), and only toward a
     *       public or allowlisted apiserver ({@link KubeconfigServerPolicy}, 400
     *       {@code KUBECONFIG_SERVER_NOT_ALLOWED}) — a rule replayed on the kubeconfig IN PLACE when they
     *       change only the namespace or the context: credentials set by the platform are not
     *       redirected to another namespace. They never point graal-api's own identity
     *       ({@code in-cluster} mode) to another namespace (403); any other member: 403
     *       {@code KUBECONFIG_TENANT_ADMIN_ONLY};</li>
     *   <li>the kubeconfig follows {@link KubeconfigPolicy} (400 {@code INVALID_KUBECONFIG}) and its named
     *       context is declared in it;</li>
     *   <li>its permissions in the namespace are checked ({@link InfrastructureAccessCheckAdapter}): 400
     *       {@code KUBECONFIG_UNREACHABLE} or {@code KUBECONFIG_INSUFFICIENT_RIGHTS} — except with
     *       {@code skipCheck}, reserved to the platform administrator (403 otherwise).</li>
     * </ol>
     */
    Mono<Void> checkTargetWrite(Tenant tenant, Infrastructure old, Infrastructure updated, boolean creating, boolean skipCheck) {
        KubernetesTarget after = kubernetesOf(updated);
        TargetChange change = after == null ? new TargetChange(false, false, false, false) : TargetChange.of(kubernetesOf(old), after);
        // `trusted` NEVER comes from the body (read-only mixin): that of the row, or true at creation.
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
                    // Review of 2026-10-24 (ADR 0025): by a tenant administrator, the target points to a cluster
                    // they control — no secret will go there, and its client will pin the validated address.
                    // Counter-review (A): the platform only restores trust if IT provides the credentials
                    // (a kubeconfig in the request) or graal-api's identity (in-cluster, frompod); changing
                    // only the namespace, the context or the mode keeps the tenant's kubeconfig, and the previous value.
                    // Final check (1): outside kubeconfig mode, whoever the author, the kubeconfig that the
                    // request does not provide is removed — otherwise a mode round trip (in-cluster, then kubeconfig without
                    // giving one) would bring back, as trusted, the tenant's kubeconfig left in the database.
                    if (!kubeconfigMode(after) && !change.kubeconfig() && after.getKubeconfig() != null) {
                        log.info("Infrastructure {}: leaving kubeconfig mode, the existing kubeconfig is removed", old == null ? "(new)" : old.getId());
                        after.setKubeconfig(null);
                    }
                    KubernetesTarget before = kubernetesOf(old);
                    boolean sameKubeconfigBefore = before != null && kubeconfigMode(before)
                            && Objects.equals(before.getKubeconfig(), after.getKubeconfig());
                    // In kubeconfig mode, trust only comes from the platform: the kubeconfig provided in the
                    // request, or the previous one, unchanged, of a target already trusted in kubeconfig mode. Outside this
                    // mode, graal-api's identity (in-cluster, frompod) — by the platform only.
                    boolean trusted = !tenantAdministrator && (kubeconfigMode(after)
                            ? creating || change.kubeconfig() || (trustedBefore && sameKubeconfigBefore)
                            : true);
                    updated.setTrusted(trusted);
                    after.setUntrusted(!trusted);
                    Mono<Void> rights = tenantAdministrator ? tenantAdministratorMayWrite(tenant, old, after, change, creating) : Mono.empty();
                    // The permission BEFORE validation (RightBeforeValidationTest): a refusal says nothing about the body.
                    return rights
                            .then(Mono.defer(() -> {
                                // Counter-review (B): PLATFORM credentials never survive the move to
                                // untrusted — otherwise, in two PATCHes (in-cluster mode, then back to kubeconfig in
                                // another namespace), the kubeconfig returned intact by the JSON Patch would be redirected.
                                if (tenantAdministrator && trustedBefore && !creating && !change.kubeconfig() && after.getKubeconfig() != null) {
                                    log.info("Infrastructure {}: target written by a tenant administrator without a kubeconfig, the platform's one is removed", old.getId());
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
     * Counter-review (D): the target of an infrastructure that carries workspaces, endpoints, streams or warehouses
     * does
     * not change cluster or namespace (409 {@code INFRASTRUCTURE_TARGET_IN_USE}) — their objects stay
     * on the old one, and what follows (file upload, stop, deletion) would go to the new one. A kubeconfig
     * renewed for the SAME clusters (same apiserver, same authority) passes: that is a token rotation.
     * A target that loses trust (written by a tenant administrator) is a move.
     */
    private Mono<Void> notInUse(Infrastructure old, KubernetesTarget after, TargetChange change, boolean losesTrust) {
        KubernetesTarget before = kubernetesOf(old);
        // Final check (3): a loss of trust counts as a move — served workloads do not
        // run on an untrusted cluster.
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

    /** The namespace of the target: empty = none (set to {@code null}), otherwise a DNS-1123 label (explicit 400). */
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
        // A creation by a non-platform-administrator is ALWAYS private (createLocalInfrastructure).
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
                        // Review of 2026-10-24, point 6: credentials set by the PLATFORM are not redirected
                        // to another namespace or context; the tenant sends THEIR kubeconfig in the same request.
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
            log.warn("No check of the kubeconfig permissions in this context (no Kubernetes scheduler)");
            return Mono.empty();
        }
        return this.infrastructureAccessCheckAdapter.check(tenant, target)
                .flatMap(result -> result.ready() ? Mono.<Void>empty()
                        : Mono.<Void>error(StandardErrorCodes.KUBECONFIG_INSUFFICIENT_RIGHTS.wrapAsException(
                        result.namespace(), String.join(", ", result.missing()))));
    }

    /**
     * {@code POST /infrastructures/{id}/check}. Review of 2026-10-24: the infrastructure is looked up FIRST
     * (empty = 404, without saying whether the id exists for another tenant), then the permission. Who may
     * modify it: the platform; otherwise the edit permission on a PRIVATE infrastructure of the tenant, whose
     * target is a kubeconfig — graal-api's own identity (in-cluster, frompod) and the platform's apiserver
     * are not probed by a tenant (403).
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
                        // The platform writes the row where it is: global, or private to the tenant (writeTenant).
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
        // A global one is only deleted by the platform (repository without a tenant); a tenant only
        // deletes its private rows. No row deleted = empty = 404, never a silent 202.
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
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.INFRASTRUCTURE, deleted.getId()).thenReturn(deleted));
    }


    @Override
    public Mono<Long> deletePrivateInfrastructuresOfTenant(Tenant tenant) {
        // The permission is that of deleting the tenant (platform), already decided by the caller. The
        // `PRIVATE_TYPE` filter discards the globals that the read also returns; writing under `tenant` excludes them
        // anyway.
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
     * The tenant under which the PLATFORM writes a row: empty for a global one, the tenant of the request
     * for an infrastructure that is private to it — those set by {@code private_tenant_id}
     * ({@link #createPrivateInfrastructure}). Before (2026-11-03, measured on dev and prod), the platform always
     * wrote
     * under the perimeter of the globals: {@code DELETE} of a private infrastructure returned 404, and the
     * row — its sealed kubeconfig included — survived the deletion of the tenant. The read perimeter
     * ({@code findInfrastructureById}) has already discarded the private rows of ANOTHER tenant.
     */
    private Mono<Optional<Tenant>> writeTenant(Tenant tenant, String id) {
        return this.infrastructureRepositoryAdapter.findOwnerTenantId(id)
                .defaultIfEmpty("")
                .map(owner -> tenant != null && owner.equals(tenant.getId()) ? Optional.of(tenant) : Optional.<Tenant>empty());
    }

    /**
     * The PLATFORM administrator, the only one to write global infrastructures (2026-10-03). Before:
     * any token issued by the {@code admin} realm — an Application, a client without {@code platform-admin} —,
     * the same weakness as the one found on the runtimes catalog (debt 52).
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
                                // A tenant infrastructure is only read and written as `private`
                                // (R2dbcInfrastructureRepositoryAdapterImpl): any other type made it
                                // invisible to its own tenant, a ghost row (2026-10-03).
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
