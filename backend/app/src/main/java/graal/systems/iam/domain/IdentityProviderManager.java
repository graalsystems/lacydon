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
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.iam.port.IdentityProviderManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
     * Balayage des lectures (2026-10-05) : tout membre lisait la configuration des fournisseurs
     * d'identité du locataire. Désormais {@code /tenant/admin}, ou {@code /identity-provider/read}
     * (aucun rôle seedé ne le porte hors du Tenant Administrator) ; sinon liste filtrée et 404.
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
        // Le droit D'ABORD : une erreur de forme ne se révèle qu'à qui peut créer (balayage des écritures).
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.IDENTITY_PROVIDER_CREATE,
                Mono.defer(() -> {
                    // Keycloak exige type, identifiant et secret client : leur absence sortait en NPE (Map.of), donc
                    // 500, au milieu de la création (2026-10-05). 400 nommé, AVANT tout appel à Keycloak.
                    if (identityProvider.getType() == null || identityProvider.getType().isBlank()) {
                        return Mono.error(graal.systems.core.SharedErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
                    }
                    // F8.8 (2026-10-10) : ce que chaque type exige (OIDC, SAML, LDAP/AD, social), cles de metadata
                    // comprises — 400 IDENTITY_PROVIDER_INVALID nommé, rien de créé à moitié.
                    java.util.Optional<String> problem = graal.systems.iam.IdentityProviderTypes.problem(identityProvider);
                    if (problem.isPresent()) {
                        return Mono.error(StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException(problem.get()));
                    }
                    // ADR 0128 : renvoi d'office vers ce fournisseur — un seul par locataire, posé avant l'écriture en base
                    // et défait avec le fournisseur si elle échoue.
                    boolean redirect = graal.systems.iam.IdentityProviderTypes.autoRedirect(identityProvider);
                    return (redirect ? noOtherRedirect(tenant, identityProvider.getId()) : Mono.<Void>empty())
                            .then(Mono.defer(() -> this.remoteIdentityProviderRegistryAdapter.createIdentityProvider(tenant, identityProvider)))
                            .flatMap(remote -> (redirect ? this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, remote.getId()) : Mono.<Void>empty())
                                    .then(Mono.defer(() -> this.localIdentityProviderRepositoryAdapter.createIdentityProvider(tenant, remote)))
                                    // La compensation n'était pas SOUSCRITE (onErrorContinue + Mono jeté) : un échec de
                                    // l'écriture en base laissait le fournisseur orphelin dans Keycloak (2026-10-05).
                                    // onErrorResume la souscrit, puis rend l'erreur d'origine.
                                    .onErrorResume(error -> (redirect ? clearRedirect(tenant, identityProvider.getId()) : Mono.<Void>empty())
                                            .then(this.remoteIdentityProviderRegistryAdapter.deleteIdentityProvider(tenant, identityProvider))
                                            .onErrorResume(cleanup -> {
                                                log.error("Le fournisseur d'identité {} n'a pas pu être retiré de Keycloak : il y reste orphelin ({})",
                                                        identityProvider.getId(), cleanup.getClass().getSimpleName());
                                                return Mono.empty();
                                            })
                                            .then(Mono.error(error))));
                }));
    }

    /**
     * ADR 0128 : un seul fournisseur du locataire renvoie d'office. 400 nommé quand un autre que {@code id} le fait
     * déjà — l'administrateur le coupe d'abord (geste explicite : on ne détourne pas en silence la connexion de tous).
     */
    private Mono<Void> noOtherRedirect(Tenant tenant, String id) {
        return this.localIdentityProviderRepositoryAdapter.findIdentityProviders(tenant)
                .filter(other -> !java.util.Objects.equals(other.getId(), id) && graal.systems.iam.IdentityProviderTypes.autoRedirect(other))
                .next()
                .flatMap(other -> Mono.<Void>error(StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException("identity provider "
                        + other.getName() + " (" + other.getId() + ") already redirects automatically: set its metadata."
                        + graal.systems.iam.IdentityProviderTypes.AUTO_REDIRECT + " to false first")));
    }

    /** Retire le renvoi d'office, au mieux : un renvoi vers un fournisseur disparu rend de toute façon le formulaire du realm. */
    private Mono<Void> clearRedirect(Tenant tenant, String id) {
        return this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, null)
                .onErrorResume(e -> {
                    log.warn("Renvoi d'office vers le fournisseur d'identité {} non retiré du realm ({})", id, e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<IdentityProvider> updateIdentityProvider(Tenant tenant, IdentityProvider oldIdentityProvider, IdentityProvider newIdentityProvider) {
        // `client_secret` est en écriture seule : il ne survit pas à l'aller-retour JSON du PATCH et revenait
        // nul — tout PATCH (un renommage) EFFAÇAIT le secret en base (2026-10-04, WritesAreRealTest). Absent du
        // patch, il garde sa valeur.
        if (newIdentityProvider.getClientSecret() == null) {
            newIdentityProvider.setClientSecret(oldIdentityProvider.getClientSecret());
        }
        // Pas de dérive silencieuse avec Keycloak (2026-10-05) : le type ne se change pas en place (le
        // fournisseur Keycloak serait d'une autre sorte) ; ce que Keycloak porte (nom affiché, identifiant et
        // secret client) lui est reporté D'ABORD, et seulement si cela change — un échec n'écrit rien en base.
        if (!java.util.Objects.equals(oldIdentityProvider.getType(), newIdentityProvider.getType())) {
            return Mono.error(StandardErrorCodes.IDENTITY_PROVIDER_TYPE_IMMUTABLE.wrapAsException(oldIdentityProvider.getId()));
        }
        boolean remoteChanged = !java.util.Objects.equals(oldIdentityProvider.getName(), newIdentityProvider.getName())
                || !java.util.Objects.equals(oldIdentityProvider.getClientId(), newIdentityProvider.getClientId())
                || !java.util.Objects.equals(oldIdentityProvider.getClientSecret(), newIdentityProvider.getClientSecret())
                // F8.8 : la configuration propre (URL, DN, certificat…) vit aussi chez Keycloak — sauf le renvoi d'office,
                // qui est un réglage du FLUX du realm (ADR 0128), reporté à part.
                || !java.util.Objects.equals(withoutRedirect(oldIdentityProvider), withoutRedirect(newIdentityProvider));
        boolean redirectBefore = graal.systems.iam.IdentityProviderTypes.autoRedirect(oldIdentityProvider);
        boolean redirectAfter = graal.systems.iam.IdentityProviderTypes.autoRedirect(newIdentityProvider);
        if (!java.util.Objects.equals(metadataOf(oldIdentityProvider), metadataOf(newIdentityProvider))) {
            // Un PATCH de la configuration ne laisse pas un fournisseur incomplet ou une clé inconnue : même
            // contrôle qu'à la création (un renommage d'un fournisseur d'avant F8.8 n'y est pas soumis).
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
        // ADR 0128 : le renvoi d'office, posé ou retiré dans le realm AVANT l'écriture en base (un échec n'écrit rien).
        Mono<Void> redirect = redirectBefore == redirectAfter ? Mono.empty()
                : redirectAfter
                ? noOtherRedirect(tenant, oldIdentityProvider.getId())
                        .then(Mono.defer(() -> this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, oldIdentityProvider.getId())))
                : Mono.defer(() -> this.remoteIdentityProviderRegistryAdapter.redirectByDefault(tenant, null));
        return this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY_PROVIDER, oldIdentityProvider.getId(), CommonActions.IDENTITY_PROVIDER_EDIT,
                remote.then(redirect).then(Mono.defer(() -> this.localIdentityProviderRepositoryAdapter.updateIdentityProvider(tenant, newIdentityProvider)))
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
                        .flatMap(IdentityProvider -> (graal.systems.iam.IdentityProviderTypes.autoRedirect(IdentityProvider)
                                ? clearRedirect(tenant, id) : Mono.<Void>empty())
                                .then(this.remoteIdentityProviderRegistryAdapter.deleteIdentityProvider(tenant, IdentityProvider))
                                .then(this.localIdentityProviderRepositoryAdapter.deleteIdentityProviderById(tenant, id))
                                .thenReturn(IdentityProvider)));
    }
}
