package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.Neo4jDataStoreOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreEnginePolicyRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.domain.DataStoreEngineRegistry;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.port.DataStorePolicyInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * La politique des moteurs de magasins gérés (ADR 0120 §3, décision D4). Lire : tout membre du locataire (la console
 * borne le formulaire de création, le low-code lit les copies par défaut). Écrire : l'administrateur de la PLATEFORME
 * seul ({@link RbacService#isPlatformAdministrator()}, comme {@code /instance-types} et {@code /tenants/{id}/quotas}),
 * 403 {@code UNAUTHORIZED} pour tout autre, l'administrateur du locataire compris ; le corps n'est lu qu'APRÈS ce
 * contrôle ({@code RightBeforeValidationTest}).
 *
 * <p>Neo4j Enterprise (BYOL) : la référence de licence se pose sur la ligne D'UN locataire ; graal note qui l'a attestée
 * et quand. Sans elle, {@code enterprise} ne peut pas figurer dans les éditions du locataire (400), et un magasin
 * Enterprise répond 501 {@code datastore.neo4j-enterprise}.</p>
 */
@Slf4j
@Service
public class DataStorePolicyManager implements DataStorePolicyInputPort {

    private final DataStoreEnginePolicyRepositoryAdapter repository;
    private final DataStoreEngineRegistry engines;
    private final RbacService rbacService;
    private final TenantRegistryAdapter tenants;
    private final InstantFactory instantFactory;

    /** Lot 9 : {@code capability.scale_down} n'est vrai que si le drapeau d'exécution l'est (sinon la descente est un 501). */
    @lombok.Setter
    @org.springframework.beans.factory.annotation.Value("${graal.datastore.scale-down.enabled:false}")
    private boolean scaleDownEnabled;

    @Autowired
    public DataStorePolicyManager(DataStoreEnginePolicyRepositoryAdapter repository, DataStoreEngineRegistry engines, RbacService rbacService,
                                  TenantRegistryAdapter tenants, InstantFactory instantFactory) {
        this.repository = repository;
        this.engines = engines;
        this.rbacService = rbacService;
        this.tenants = tenants;
        this.instantFactory = instantFactory;
    }

    @Override
    public Flux<DataStoreEnginePolicy> findEngines(Tenant tenant) {
        return this.repository.findPolicies(tenant.getId()).collectList()
                .flatMapMany(rows -> Flux.fromIterable(DataStorePolicies.effective(tenant.getId(), rows)))
                .map(this::withAvailability);
    }

    @Override
    public Mono<DataStoreEnginePolicy> effective(Tenant tenant, String engine) {
        return this.repository.findPolicies(tenant.getId()).collectList()
                .map(rows -> withAvailability(DataStorePolicies.effective(engine, tenant.getId(), rows)));
    }

    /** {@code available} : la politique l'active ET un moteur l'implémente avec une image Harbor ; sinon le motif. */
    DataStoreEnginePolicy withAvailability(DataStoreEnginePolicy policy) {
        String reason = Boolean.FALSE.equals(policy.getEnabled()) ? "disabled by the platform" : this.engines.unavailable(policy.getEngine());
        policy.setAvailable(reason == null);
        policy.setUnavailableReason(reason);
        if (policy.getCapability() != null) {
            policy.getCapability().setScaleDown(this.scaleDownEnabled && policy.getCapability().isScaleDown());
        }
        return policy;
    }

    @Override
    public Mono<DataStoreEnginePolicy> setDefault(String engine, Mono<DataStoreEnginePolicy> body) {
        return platformOnly().then(Mono.defer(() -> knownEngine(engine)
                .flatMap(e -> body.switchIfEmpty(Mono.error(() -> DataStorePolicies.invalid("a policy is required")))
                        .flatMap(b -> {
                            if (StringUtils.isNotBlank(b.getLicenceReference())) {
                                return Mono.error(DataStorePolicies.invalid("licence_reference is attested per tenant: PUT /tenants/{tenantId}/datastore-engines/" + e));
                            }
                            DataStoreEnginePolicy p = DataStorePolicies.validatePolicy(e, b);
                            if (p.getEditions().contains(Neo4jDataStoreOptions.ENTERPRISE)) {
                                return Mono.error(DataStorePolicies.invalid("editions: enterprise is allowed per tenant, with an attested licence"));
                            }
                            p.setTenantId(null);
                            p.setUpdated(this.instantFactory.now());
                            return this.repository.savePolicy(p);
                        }))
                .then(Mono.defer(() -> this.repository.findPolicies(null).collectList()
                        .map(rows -> withAvailability(DataStorePolicies.effective(engine, null, rows)))))));
    }

    @Override
    public Mono<DataStoreEnginePolicy> setForTenant(String tenantId, String engine, Mono<DataStoreEnginePolicy> body) {
        return platformOnly().then(Mono.defer(() -> knownEngine(engine)
                .flatMap(e -> target(tenantId)
                        .flatMap(tenant -> body.switchIfEmpty(Mono.error(() -> DataStorePolicies.invalid("a policy is required")))
                                .flatMap(b -> principal().flatMap(who -> {
                                    DataStoreEnginePolicy p = DataStorePolicies.validatePolicy(e, b);
                                    p.setTenantId(tenant.getId());
                                    p.setUpdated(this.instantFactory.now());
                                    String licence = StringUtils.trimToNull(b.getLicenceReference());
                                    if (licence != null) {
                                        if (licence.length() > 255) {
                                            return Mono.error(DataStorePolicies.invalid("licence_reference is 255 characters at most"));
                                        }
                                        // Une ATTESTATION de l'administrateur : qui, quand. Pas une vérification de la licence.
                                        p.setLicenceReference(licence);
                                        p.setLicenceAttestedBy(who);
                                        p.setLicenceAttestedAt(this.instantFactory.now());
                                    }
                                    if (p.getEditions().contains(Neo4jDataStoreOptions.ENTERPRISE) && licence == null) {
                                        return Mono.error(DataStorePolicies.invalid("editions: enterprise needs a licence_reference (BYOL)"));
                                    }
                                    log.info("Politique {} du locataire {} posée par {} (licence attestée : {})", e, tenant.getId(), who, licence != null);
                                    return this.repository.savePolicy(p);
                                }))
                                .then(Mono.defer(() -> effective(tenant, e)))))));
    }

    @Override
    public Mono<Void> deleteForTenant(String tenantId, String engine) {
        return platformOnly().then(Mono.defer(() -> knownEngine(engine)
                .flatMap(e -> target(tenantId).flatMap(tenant -> this.repository.deleteTenantPolicy(tenant.getId(), e)))
                .flatMap(deleted -> deleted ? Mono.<Void>empty()
                        : Mono.error(new NothingWrittenException(StandardErrorCodes.DATASTORE_ENGINE_POLICY_NOT_FOUND.getError(engine, tenantId))))));
    }

    private Mono<String> knownEngine(String engine) {
        String e = DataStoreEngines.normalise(engine);
        return DataStoreEngines.known(e) ? Mono.just(e)
                : Mono.error(DataStorePolicies.invalid("engine must be one of " + DataStoreEngines.ENGINES));
    }

    private Mono<Tenant> target(String tenantId) {
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.TENANT_NOT_FOUND.getError(tenantId))));
    }

    private Mono<Void> platformOnly() {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty() : Mono.<Void>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }

    /** Qui atteste : le nom du principal du jeton (jamais une valeur secrète). */
    private Mono<String> principal() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(Authentication::getName)
                .defaultIfEmpty("platform-administrator");
    }
}
