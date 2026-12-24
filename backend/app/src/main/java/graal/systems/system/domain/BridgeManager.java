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

import graal.systems.system.Bridge;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.BridgeRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.BridgeManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class BridgeManager implements BridgeManagerInputPort {

    private final BridgeRepositoryAdapter bridgeRepositoryAdapter;
    private final SearchOperationAdapter searchOperationAdapter;
    private final InstantFactory instantFactory;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final RbacService rbacService;

    /** The YARN bridge (ADR 0054): absent if the domain is switched off. */
    @Autowired(required = false)
    private graal.systems.system.port.YarnBridgeClientPort yarnBridgeClient;

    @Override
    public Mono<Bridge> updateBridge(Tenant tenant, Bridge oldBridge, Bridge newBridge) {
        // The type is not modifiable (the UPDATE does not write it): without this, a PATCH `replace /type` had
        // checkYarnBridge and withoutRenderedConfiguration check a type that the database does not keep — a `yarn`
        // bridge then changed project without /project/edit, and its rendered configuration (token, S3 keys) was
        // stored in clear text (security review of 2026-10-23, item 1).
        if (newBridge != null && oldBridge != null && !StringUtils.equalsIgnoreCase(oldBridge.getType(), newBridge.getType())) {
            return Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                    "the type of a bridge cannot be changed (" + oldBridge.getType() + ")"));
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.BRIDGE, oldBridge.getId(), CommonActions.BRIDGE_EDIT,
                checkYarnBridge(tenant, newBridge).then(Mono.defer(() ->
                        this.bridgeRepositoryAdapter.updateBridge(tenant, withoutRenderedConfiguration(newBridge))))
        );
    }

    /**
     * The {@code configuration} of a {@code yarn} bridge is RENDERED at each read ({@code findBridgeById}:
     * Hadoop files and, for whoever can modify the bridge and use its identity, the token file). The PATCH
     * applies to the bridge as {@code findBridgeById} returns it: without this, this rendering — token included
     * — was SAVED in the database, then read back by {@code findBridges} for any reader of the bridge (found on
     * 2026-10-19 while porting the console form). It is never data of the bridge: emptied on creation and on
     * each modification.
     */
    static Bridge withoutRenderedConfiguration(Bridge bridge) {
        if (bridge != null && "yarn".equalsIgnoreCase(bridge.getType())) {
            bridge.setConfiguration(new HashMap<>());
        }
        return bridge;
    }

    /**
     * ADR 0054: a {@code yarn} bridge runs its clients' applications under the identity it names, in the project
     * it names. Naming it therefore requires what putting this identity on a job requires ({@code /identity/use}
     * on it, or being it: 400 {@code IDENTITY_NOT_USABLE}, like {@code JobManager}), and {@code /project/edit}
     * on the project — otherwise {@code /bridge/create} would be enough to act under any identity of the tenant.
     * Checked on creation and on each modification of a {@code yarn} bridge.
     */
    Mono<Void> checkYarnBridge(Tenant tenant, Bridge bridge) {
        if (bridge == null || !"yarn".equalsIgnoreCase(bridge.getType())) {
            return Mono.empty();
        }
        String identityId = graal.systems.system.YarnBridgeMetadata.get(bridge, graal.systems.system.YarnBridgeMetadata.IDENTITY);
        String projectId = graal.systems.system.YarnBridgeMetadata.get(bridge, graal.systems.system.YarnBridgeMetadata.PROJECT);
        for (String key : new String[]{graal.systems.system.YarnBridgeMetadata.IDENTITY,
                graal.systems.system.YarnBridgeMetadata.PROJECT,
                graal.systems.system.YarnBridgeMetadata.INFRASTRUCTURE,
                graal.systems.system.YarnBridgeMetadata.BUCKET}) {
            if (StringUtils.isBlank(graal.systems.system.YarnBridgeMetadata.get(bridge, key))) {
                return Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "a yarn bridge names " + key + " in its metadata (ADR 0054)"));
            }
        }
        try {
            graal.systems.system.YarnHdfsMounts.parse(graal.systems.system.YarnBridgeMetadata.get(bridge,
                    graal.systems.system.YarnHdfsMounts.KEY));
        } catch (IllegalArgumentException e) {
            return Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage()));
        }
        return canUseIdentity(tenant, identityId)
                .flatMap(granted -> granted ? Mono.<Void>empty()
                        : Mono.error(() -> StandardErrorCodes.IDENTITY_NOT_USABLE.wrapAsException(identityId)))
                .then(Mono.defer(() -> this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, projectId,
                        CommonActions.PROJECT_EDIT, Mono.just(true))))
                .then();
    }

    private Mono<Boolean> callerIsUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .map(a -> AuthenticationType.USER.equals(((InternalAuthentication) a).getType()))
                .defaultIfEmpty(false);
    }

    /**
     * A long-lived S3 key leaves graal: the trace says who received it, for which bridge and which bucket (without
     * value).
     */
    private Mono<Void> auditS3Keys(Tenant tenant, Bridge bridge) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .mapNotNull(a -> AbstractRbacService.principalIdOf((InternalAuthentication) a))
                .defaultIfEmpty("?")
                .doOnNext(principal -> log.info("AUDIT YARN bridge: S3 keys of the bucket handed out tenant={} bridge={} principal={}",
                        tenant.getId(), bridge.getId(), principal))
                .then();
    }

    private Mono<Boolean> canUseIdentity(Tenant tenant, String identityId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .flatMap(authentication -> AuthenticationType.CLIENT.equals(authentication.getType())
                        && identityId.equals(AbstractRbacService.principalIdOf(authentication))
                        ? Mono.just(true)
                        : this.rbacService.hasPermission(tenant, Scope.of(CommonActions.IDENTITY, identityId, CommonActions.IDENTITY_USE)))
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Page<Bridge>> findBridges(Tenant tenant, Pageable pageable) {
        return this.bridgeRepositoryAdapter.findAllBridges(tenant, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasPermission(tenant, b, CommonActions.BRIDGE_READ))
                        // a configuration saved before the fix (rendering, token included) is never read back
                        .map(BridgeManager::withoutRenderedConfiguration)
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<Bridge> findBridgeById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.BRIDGE, id, CommonActions.BRIDGE_READ,
                        this.bridgeRepositoryAdapter.findBridgeById(tenant, id))
                .flatMap(bridge -> {
                    if (!"yarn".equalsIgnoreCase(bridge.getType())) {
                        return Mono.just(bridge);
                    }
                    // Without graal's YARN bridge (domain switched off), no more configuration to render: the old rendering
                    // (*-site.xml.ftl templates and the legacy `yarn-rpc` client library) is removed (ADR 0105, H0).
                    if (this.yarnBridgeClient == null) {
                        return Mono.error(new graal.systems.core.FeatureDisabledException("yarn-bridge"));
                    }
                    // ADR 0054: the configuration of a stock Hadoop client for whoever reads the bridge; the token file
                    // (which acts under the bridge identity) and the S3 keys of the bucket only for whoever can MODIFY it and
                    // use that identity — a mere reader receives the configuration without token or key.
                    String identityId = graal.systems.system.YarnBridgeMetadata.get(bridge,
                            graal.systems.system.YarnBridgeMetadata.IDENTITY);
                    Mono<Boolean> mayHoldToken = StringUtils.isBlank(identityId) ? Mono.just(false)
                            : this.rbacService.hasPermission(tenant, CommonActions.BRIDGE, bridge.getId(), CommonActions.BRIDGE_EDIT)
                            .flatMap(edit -> edit ? canUseIdentity(tenant, identityId) : Mono.just(false));
                    // The bucket's S3 keys do not live longer than the permissions that had them handed out: to a
                    // USER only — an agent or an application (CLIENT token) stays governed request by
                    // request (ADR 0080) and takes no long-lived keys with it (review of 2026-10-23, item 4).
                    return Mono.zip(mayHoldToken, callerIsUser())
                            .flatMap(t -> this.yarnBridgeClient.clientConfiguration(tenant, bridge, t.getT1(), t.getT1() && t.getT2()))
                            .flatMap(configuration -> {
                                bridge.setConfiguration(new HashMap<>(configuration));
                                return configuration.containsKey(graal.systems.system.port.YarnBridgeClientPort.S3_FILE)
                                        ? auditS3Keys(tenant, bridge).thenReturn(bridge) : Mono.just(bridge);
                            });
                });
    }

    @Override
    public Mono<Bridge> createBridge(Tenant tenant, Bridge bridge) {
        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.BRIDGE_CREATE,
                                                checkYarnBridge(tenant, bridge).then(this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.BRIDGES_MAX, 1)
                                                        .flatMap(b -> {
                                                            if (b.getT1()) {
                                                                Instant now = this.instantFactory.now();
                                                                bridge.setUpdated(now);
                                                                bridge.setCreated(now);
                                                                return this.bridgeRepositoryAdapter.createBridge(tenant, withoutRenderedConfiguration(bridge))
                                                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                        .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BRIDGES_MAX, 1).thenReturn(p));
                                                            }
                                                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("bridges", b.getT2(), b.getT3(), b.getT4()));
                                                        })))
                                        .flatMap(p -> {
                                            // Assign to a real user, or assign from a client app and use owner
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                return this.rbacService.assignForCurrentUser(tenant, CommonRoles.BRIDGE_OWNER, CommonActions.BRIDGE, p.getId()).thenReturn(p);
                                            }
                                            log.debug("Assign for owner {}", bridge.getOwner());
                                            return this.rbacService.assign(
                                                    tenant,
                                                    CommonRoles.BRIDGE_OWNER,
                                                    authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                    bridge.getOwner(),
                                                    CommonActions.BRIDGE,
                                                    p.getId()
                                            ).thenReturn(p);
                                        })
                        );
    }

    @Override
    public Mono<Bridge> deleteBridgeById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.BRIDGE, id, CommonActions.BRIDGE_DELETE,
                this.bridgeRepositoryAdapter.findBridgeById(tenant, id)
                        .flatMap(r -> this.bridgeRepositoryAdapter.deleteBridge(tenant, r)
                                .then(this.searchOperationAdapter.delete(tenant, r))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BRIDGES_MAX, -1))
                                .thenReturn(r)
                        )
        )
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.BRIDGE, deleted.getId()).thenReturn(deleted));
    }
}
