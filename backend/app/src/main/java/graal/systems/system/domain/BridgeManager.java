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

    /** Le pont YARN (ADR 0054) : absent si le domaine est coupé. */
    @Autowired(required = false)
    private graal.systems.system.port.YarnBridgeClientPort yarnBridgeClient;

    @Override
    public Mono<Bridge> updateBridge(Tenant tenant, Bridge oldBridge, Bridge newBridge) {
        // Le type n'est pas modifiable (l'UPDATE ne l'écrit pas) : sans ceci, un PATCH `replace /type` faisait
        // contrôler checkYarnBridge et withoutRenderedConfiguration sur un type que la base ne garde pas — un pont
        // `yarn` changeait alors de projet sans /project/edit, et sa configuration rendue (jeton, clés S3) était
        // enregistrée en clair (revue de sécurité du 2026-10-23, point 1).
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
     * La {@code configuration} d'un pont {@code yarn} est RENDUE à chaque lecture ({@code findBridgeById} : fichiers
     * Hadoop et, pour qui peut modifier le pont et utiliser son identité, le fichier de jetons). Le PATCH s'applique au
     * pont tel que {@code findBridgeById} le rend : sans ceci, ce rendu — jeton compris — était ENREGISTRÉ en base,
     * puis relu par {@code findBridges} pour tout lecteur du pont (trouvé le 2026-10-19 en portant le formulaire de la
     * console). Elle n'est jamais une donnée du pont : vidée à la création et à chaque modification.
     */
    static Bridge withoutRenderedConfiguration(Bridge bridge) {
        if (bridge != null && "yarn".equalsIgnoreCase(bridge.getType())) {
            bridge.setConfiguration(new HashMap<>());
        }
        return bridge;
    }

    /**
     * ADR 0054 : un pont {@code yarn} fait tourner les applications de ses clients sous l'identité qu'il nomme, dans
     * le projet qu'il nomme. Le nommer exige donc ce que poser cette identité sur un job exige
     * ({@code /identity/use} sur elle, ou être elle : 400 {@code IDENTITY_NOT_USABLE}, comme {@code JobManager}),
     * et {@code /project/edit} sur le projet — sinon {@code /bridge/create} suffirait pour agir sous n'importe quelle
     * identité du locataire. Contrôlé à la création et à chaque modification d'un pont {@code yarn}.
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
                        "un pont yarn nomme dans ses métadonnées " + key + " (ADR 0054)"));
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

    /** Une clé S3 durable sort de graal : la trace dit qui l'a reçue, pour quel pont et quel bucket (sans valeur). */
    private Mono<Void> auditS3Keys(Tenant tenant, Bridge bridge) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .mapNotNull(a -> AbstractRbacService.principalIdOf((InternalAuthentication) a))
                .defaultIfEmpty("?")
                .doOnNext(principal -> log.info("AUDIT pont YARN : clés S3 du bucket remises tenant={} bridge={} principal={}",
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
                        // une configuration enregistrée avant le correctif (rendu, jeton compris) n'est jamais relue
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
                    // Sans le pont YARN de graal (domaine coupé), plus de configuration à rendre : l'ancien rendu
                    // (gabarits *-site.xml.ftl et bibliothèque cliente `yarn-rpc` du legacy) est retiré (ADR 0105, H0).
                    if (this.yarnBridgeClient == null) {
                        return Mono.error(new graal.systems.core.FeatureDisabledException("yarn-bridge"));
                    }
                    // ADR 0054 : la configuration d'un client Hadoop stock pour qui lit le pont ; le fichier de jetons
                    // (qui agit sous l'identité du pont) et les clés S3 du bucket seulement pour qui peut le MODIFIER et
                    // utiliser cette identité — un simple lecteur reçoit la configuration sans jeton ni clé.
                    String identityId = graal.systems.system.YarnBridgeMetadata.get(bridge,
                            graal.systems.system.YarnBridgeMetadata.IDENTITY);
                    Mono<Boolean> mayHoldToken = StringUtils.isBlank(identityId) ? Mono.just(false)
                            : this.rbacService.hasPermission(tenant, CommonActions.BRIDGE, bridge.getId(), CommonActions.BRIDGE_EDIT)
                            .flatMap(edit -> edit ? canUseIdentity(tenant, identityId) : Mono.just(false));
                    // Les clés S3 du bucket ne vivent pas plus longtemps que les droits qui les ont fait remettre : à un
                    // UTILISATEUR seulement — un agent ou une application (jeton CLIENT) reste gouverné requête par
                    // requête (ADR 0080) et n'emporte pas de clés durables (revue du 2026-10-23, point 4).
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
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.BRIDGE, deleted.getId()).thenReturn(deleted));
    }
}
