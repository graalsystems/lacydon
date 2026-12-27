package graal.systems.iam.domain;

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

import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.Tenant;
import graal.systems.core.ConflictException;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.iam.port.IdentityProviderManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class IdentityProviderManager implements IdentityProviderManagerInputPort {

    private final InstantFactory instantFactory;
    private final LocalIdentityProviderRepositoryAdapter localIdentityProviderRepositoryAdapter;
    private final RemoteIdentityProviderRegistryAdapter remoteIdentityProviderRegistryAdapter;
    private final RbacService rbacService;
    /** ADR 0129; absent in the tests that declare nothing. */
    @lombok.Setter(onMethod_ = @Autowired)
    private DeclaredIdentityProviderList declared = new DeclaredIdentityProviderList("");

    @Override
    public Flux<IdentityProvider> findIdentityProviders(Tenant tenant) {
        return this.localIdentityProviderRepositoryAdapter.findIdentityProviders(tenant)
                .filterWhen(p -> canRead(tenant, p.getId()));
    }

    @Override
    public Mono<IdentityProvider> findIdentityProviderById(Tenant tenant, String id) {
        return this.localIdentityProviderRepositoryAdapter.findIdentityProviderById(tenant, id)
                .filterWhen(p -> canRead(tenant, p.getId()));
    }

    /**
     * Sweep of the reads (2026-10-05): any member could read the configuration of the tenant's identity
     * providers. Now {@code /tenant/admin}, or {@code /identity-provider/read}
     * (no seeded role carries it apart from the Tenant Administrator); otherwise filtered list and 404.
     */
    private Mono<Boolean> canRead(Tenant tenant, String id) {
        return this.rbacService.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.IDENTITY_PROVIDER, id, CommonActions.IDENTITY_PROVIDER_READ)));
    }

    @Override
    public Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider) {
        Instant now = this.instantFactory.now();
        identityProvider.setUpdated(now);
        identityProvider.setCreated(now);
        identityProvider.setId(UUID.randomUUID().toString());
        // The permission FIRST: a shape error is only revealed to whoever may create (sweep of the writes).
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.IDENTITY_PROVIDER_CREATE,
                Mono.defer(() -> {
                    // Keycloak requires type, client id and client secret: their absence came out as an NPE (Map.of), hence
                    // 500, in the middle of creation (2026-10-05). Explicit 400, BEFORE any call to Keycloak.
                    if (identityProvider.getType() == null || identityProvider.getType().isBlank()) {
                        return Mono.error(graal.systems.core.SharedErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
                    }
                    // F8.8 (2026-10-10): what each type requires (OIDC, SAML, LDAP/AD, social), metadata keys
                    // included — explicit 400 IDENTITY_PROVIDER_INVALID, nothing half created.
                    java.util.Optional<String> problem = graal.systems.iam.IdentityProviderTypes.problem(identityProvider);
                    if (problem.isPresent()) {
                        return Mono.error(StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException(problem.get()));
                    }
                    // ADR 0128: automatic redirect to this provider — only one per tenant, set before the database write
                    // and undone with the provider if it fails.
                    boolean redirect = graal.systems.iam.IdentityProviderTypes.autoRedirect(identityProvider);
                    return refuseDeclared(tenant, identityProvider.getName())
                            .then(redirect ? noOtherRedirect(tenant, identityProvider.getId()) : Mono.<Void>empty())
                            .then(Mono.defer(() -> this.remoteIdentityProviderRegistryAdapter.createIdentityProvider(tenant, identityProvider)))
                            .flatMap(remote -> (redirect ? this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, remote.getId()) : Mono.<Void>empty())
                                    .then(Mono.defer(() -> this.localIdentityProviderRepositoryAdapter.createIdentityProvider(tenant, remote)))
                                    // The compensation was not SUBSCRIBED (onErrorContinue + discarded Mono): a failure of
                                    // the database write left the provider orphaned in Keycloak (2026-10-05).
                                    // onErrorResume subscribes it, then returns the original error.
                                    .onErrorResume(error -> (redirect ? clearRedirect(tenant, identityProvider.getId()) : Mono.<Void>empty())
                                            .then(this.remoteIdentityProviderRegistryAdapter.deleteIdentityProvider(tenant, identityProvider))
                                            .onErrorResume(cleanup -> {
                                                log.error("Identity provider {} could not be removed from Keycloak: it remains orphaned there ({})",
                                                        identityProvider.getId(), cleanup.getClass().getSimpleName());
                                                return Mono.empty();
                                            })
                                            .then(Mono.error(error))));
                }));
    }

    /**
     * ADR 0128: only one provider of the tenant redirects automatically. Explicit 400 when one other than {@code id}
     * already does — the administrator turns it off first (explicit action: everyone's login is not silently
     * rerouted).
     */
    private Mono<Void> noOtherRedirect(Tenant tenant, String id) {
        return this.localIdentityProviderRepositoryAdapter.findIdentityProviders(tenant)
                .filter(other -> !java.util.Objects.equals(other.getId(), id) && graal.systems.iam.IdentityProviderTypes.autoRedirect(other))
                .next()
                .flatMap(other -> Mono.<Void>error(StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException("identity provider "
                        + other.getName() + " (" + other.getId() + ") already redirects automatically: set its metadata."
                        + graal.systems.iam.IdentityProviderTypes.AUTO_REDIRECT + " to false first")));
    }

    /** Removes the automatic redirect, best effort: a redirect to a vanished provider shows the realm's form anyway. */
    private Mono<Void> clearRedirect(Tenant tenant, String id) {
        return this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, null)
                .onErrorResume(e -> {
                    log.warn("Automatic redirect to identity provider {} not removed from the realm ({})", id, e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<IdentityProvider> updateIdentityProvider(Tenant tenant, IdentityProvider oldIdentityProvider, IdentityProvider newIdentityProvider) {
        // `client_secret` is write-only: it does not survive the JSON round trip of the PATCH and came back
        // null — every PATCH (a renaming) ERASED the secret in the database (2026-10-04, WritesAreRealTest). Absent from
        // the
        // patch, it keeps its value.
        if (newIdentityProvider.getClientSecret() == null) {
            newIdentityProvider.setClientSecret(oldIdentityProvider.getClientSecret());
        }
        // No silent drift from Keycloak (2026-10-05): the type is not changed in place (the
        // Keycloak provider would be of another kind); what Keycloak holds (display name, client id and
        // client secret) is carried over to it FIRST, and only if it changes — a failure writes nothing to the database.
        if (!java.util.Objects.equals(oldIdentityProvider.getType(), newIdentityProvider.getType())) {
            return Mono.error(StandardErrorCodes.IDENTITY_PROVIDER_TYPE_IMMUTABLE.wrapAsException(oldIdentityProvider.getId()));
        }
        boolean remoteChanged = !java.util.Objects.equals(oldIdentityProvider.getName(), newIdentityProvider.getName())
                || !java.util.Objects.equals(oldIdentityProvider.getClientId(), newIdentityProvider.getClientId())
                || !java.util.Objects.equals(oldIdentityProvider.getClientSecret(), newIdentityProvider.getClientSecret())
                // F8.8: the provider's own configuration (URL, DN, certificate…) also lives in Keycloak — except the automatic
                // redirect, which is a setting of the realm FLOW (ADR 0128), carried over separately.
                || !java.util.Objects.equals(withoutRedirect(oldIdentityProvider), withoutRedirect(newIdentityProvider));
        boolean redirectBefore = graal.systems.iam.IdentityProviderTypes.autoRedirect(oldIdentityProvider);
        boolean redirectAfter = graal.systems.iam.IdentityProviderTypes.autoRedirect(newIdentityProvider);
        if (!java.util.Objects.equals(metadataOf(oldIdentityProvider), metadataOf(newIdentityProvider))) {
            // A PATCH of the configuration does not leave an incomplete provider or an unknown key: same
            // check as at creation (a renaming of a pre-F8.8 provider is not subject to it).
            java.util.Optional<String> problem = graal.systems.iam.IdentityProviderTypes.ALL.contains(newIdentityProvider.getType())
                    ? graal.systems.iam.IdentityProviderTypes.problem(newIdentityProvider) : java.util.Optional.empty();
            if (problem.isPresent()) {
                return this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY_PROVIDER, oldIdentityProvider.getId(), CommonActions.IDENTITY_PROVIDER_EDIT,
                        Mono.error(StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException(problem.get())));
            }
        }
        Mono<Void> remote = remoteChanged
                ? this.remoteIdentityProviderRegistryAdapter.updateIdentityProvider(tenant, newIdentityProvider)
                : Mono.empty();
        // ADR 0128: automatic redirect, set or removed in the realm BEFORE the database write (failure writes nothing).
        Mono<Void> redirect = redirectBefore == redirectAfter ? Mono.empty()
                : redirectAfter
                ? noOtherRedirect(tenant, oldIdentityProvider.getId())
                        .then(Mono.defer(() -> this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, oldIdentityProvider.getId())))
                : Mono.defer(() -> this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, null));
        return this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY_PROVIDER, oldIdentityProvider.getId(), CommonActions.IDENTITY_PROVIDER_EDIT,
                refuseDeclared(tenant, oldIdentityProvider.getName())
                        .then(java.util.Objects.equals(oldIdentityProvider.getName(), newIdentityProvider.getName())
                                ? Mono.<Void>empty() : refuseDeclared(tenant, newIdentityProvider.getName()))
                        .then(remote).then(redirect).then(Mono.defer(() -> this.localIdentityProviderRepositoryAdapter.updateIdentityProvider(tenant, newIdentityProvider)))
        );
    }

    private static java.util.Map<String, Object> metadataOf(IdentityProvider provider) {
        return provider.getMetadata() == null || provider.getMetadata().any() == null ? java.util.Map.of() : provider.getMetadata().any();
    }

    private static java.util.Map<String, Object> withoutRedirect(IdentityProvider provider) {
        java.util.Map<String, Object> metadata = new java.util.HashMap<>(metadataOf(provider));
        metadata.remove(graal.systems.iam.IdentityProviderTypes.AUTO_REDIRECT);
        return metadata;
    }

    @Override
    public Mono<IdentityProvider> deleteIdentityProviderById(Tenant tenant, String id) {
        // TODO Transaction
        return this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY_PROVIDER, id, CommonActions.IDENTITY_PROVIDER_EDIT,
                this.localIdentityProviderRepositoryAdapter.findIdentityProviderById(tenant, id)
                        .flatMap(IdentityProvider -> refuseDeletionOfDeclared(tenant, IdentityProvider)
                                .then(graal.systems.iam.IdentityProviderTypes.autoRedirect(IdentityProvider)
                                        ? clearRedirect(tenant, id) : Mono.<Void>empty())
                                .then(this.remoteIdentityProviderRegistryAdapter.deleteIdentityProvider(tenant, IdentityProvider))
                                .then(this.localIdentityProviderRepositoryAdapter.deleteIdentityProviderById(tenant, id))
                                .thenReturn(IdentityProvider)));
    }

    /**
     * A declared provider is created and changed in the deployment: by the reconciler (system identity) and nobody
     * else. Its name is refused even while no provider bears it: one of another type, created before the first pass,
     * would keep the declared one from ever being created.
     */
    private Mono<Void> refuseDeclared(Tenant tenant, String name) {
        if (!this.declared.declares(tenant, name)) {
            return Mono.empty();
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(context -> SystemAuthentications.isSystem(context.getAuthentication()))
                .defaultIfEmpty(false)
                .flatMap(system -> system ? Mono.<Void>empty() : Mono.error(new ConflictException(
                        StandardErrorCodes.IDENTITY_PROVIDER_DECLARED.getError(name))));
    }

    /**
     * What the reconciler keeps is not deleted: the only provider of the declared name and type. What stands in its way
     * (one of another type, several of the declared one) is: it touches none of them, and nobody else could remove them.
     */
    private Mono<Void> refuseDeletionOfDeclared(Tenant tenant, IdentityProvider provider) {
        if (!this.declared.describes(tenant, provider)) {
            return Mono.empty();
        }
        return this.localIdentityProviderRepositoryAdapter.findIdentityProviders(tenant)
                .filter(other -> provider.getName().equals(other.getName()) && this.declared.describes(tenant, other))
                .count()
                .flatMap(same -> same > 1 ? Mono.<Void>empty() : refuseDeclared(tenant, provider.getName()));
    }
}
