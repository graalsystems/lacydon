package graal.systems.iam.keycloak;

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

import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import graal.systems.iam.IdentityProviderTypes;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.TestLdapConnectionRepresentation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import jakarta.ws.rs.core.Response;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KeycloakRemoteIdentityProviderRegistryAdapter implements RemoteIdentityProviderRegistryAdapter {

    private final Keycloak keycloakAdminClient;

    /**
     * F8.8 (2026-10-10) : crée le fournisseur dans le realm du locataire selon son type — courtage OIDC
     * ou SAML (configuration importée du document de découverte ou du descripteur quand il est donné),
     * ou fédération LDAP / Active Directory (composant de stockage, connexion TESTÉE avant la création,
     * lecture seule). Jamais le secret dans un journal : la classe de l'erreur seulement.
     */
    @Override
    public Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider) {
        return Mono
                .fromCallable(() -> {
                    log.debug("Create identity provider {} ({}) on {}/{}", identityProvider.getName(), identityProvider.getType(), tenant.getName(), tenant.getId());
                    RealmResource realm = this.keycloakAdminClient.realms().realm(tenant.getRealm());
                    if (IdentityProviderTypes.isFederation(identityProvider.getType())) {
                        createFederation(realm, identityProvider);
                        return identityProvider;
                    }
                    IdentityProviderRepresentation representation = KeycloakFederation.identityProvider(identityProvider, imported(realm, identityProvider));
                    try (Response response = realm.identityProviders().create(representation)) {
                        if (response.getStatus() != 201) {
                            log.error("Can not create identity provider {} on {}/{}, got {}", identityProvider.getId(), tenant.getName(), tenant.getId(),
                                    response.getStatus());
                            throw StandardErrorCodes.IDENTITY_PROVIDER_CREATION_FAILED.wrapAsException(identityProvider.getId());
                        }
                        return identityProvider;
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** La configuration importée par Keycloak (découverte OIDC, descripteur SAML), vide sans URL. */
    private static Map<String, String> imported(RealmResource realm, IdentityProvider identityProvider) {
        return KeycloakFederation.importRequest(identityProvider)
                .map(request -> {
                    try {
                        return realm.identityProviders().importFrom(request);
                    } catch (RuntimeException e) {
                        log.error("Import of the identity provider {} configuration failed ({})", identityProvider.getId(), e.getClass().getSimpleName());
                        throw StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException("the identity provider configuration at "
                                + request.get("fromUrl") + " can not be read by the identity server");
                    }
                })
                .orElse(Map.of());
    }

    private static void createFederation(RealmResource realm, IdentityProvider identityProvider) {
        String realmId = realm.toRepresentation().getId();
        ComponentRepresentation component = KeycloakFederation.ldap(identityProvider, realmId);
        // L'annuaire répond-il, avec ces identifiants ? Sinon rien n'est créé (400 nommé).
        TestLdapConnectionRepresentation probe = new TestLdapConnectionRepresentation();
        probe.setAction(component.getConfig().getFirst("authType").equals("none") ? "testConnection" : "testAuthentication");
        probe.setConnectionUrl(component.getConfig().getFirst("connectionUrl"));
        probe.setBindDn(component.getConfig().getFirst("bindDn"));
        probe.setBindCredential(component.getConfig().getFirst("bindCredential"));
        probe.setAuthType(component.getConfig().getFirst("authType"));
        probe.setUseTruststoreSpi(component.getConfig().getFirst("useTruststoreSpi"));
        probe.setStartTls(component.getConfig().getFirst("startTls"));
        try (Response tested = realm.testLDAPConnection(probe)) {
            if (tested.getStatus() / 100 != 2) {
                log.warn("LDAP connection test of {} refused by the identity server ({})", identityProvider.getId(), tested.getStatus());
                throw StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException("the directory at "
                        + component.getConfig().getFirst("connectionUrl") + " refused the connection or the bind credentials");
            }
        }
        try (Response response = realm.components().add(component)) {
            if (response.getStatus() != 201) {
                log.error("Can not create the LDAP federation {}, got {}", identityProvider.getId(), response.getStatus());
                throw StandardErrorCodes.IDENTITY_PROVIDER_CREATION_FAILED.wrapAsException(identityProvider.getId());
            }
        }
        // Premier import des comptes : best effort (une connexion importe de toute façon le compte).
        findComponent(realm, realmId, identityProvider.getId()).ifPresent(created -> {
            try {
                realm.userStorage().syncUsers(created.getId(), "triggerFullSync");
            } catch (RuntimeException e) {
                log.warn("First synchronisation of the LDAP federation {} failed ({}); users are imported at login",
                        identityProvider.getId(), e.getClass().getSimpleName());
            }
        });
    }

    private static Optional<ComponentRepresentation> findComponent(RealmResource realm, String realmId, String name) {
        return realm.components().query(realmId, KeycloakFederation.USER_STORAGE, name).stream()
                .filter(c -> name.equals(c.getName()))
                .findFirst();
    }

    @Override
    public Mono<Void> deleteIdentityProvider(Tenant tenant, IdentityProvider identityProvider) {
        return Mono
                .fromCallable(() -> {
                    try {
                        RealmResource realm = this.keycloakAdminClient.realms().realm(tenant.getRealm());
                        if (IdentityProviderTypes.isFederation(identityProvider.getType())) {
                            String realmId = realm.toRepresentation().getId();
                            // Les comptes importés partent avec le composant (Keycloak les retire).
                            findComponent(realm, realmId, identityProvider.getId())
                                    .ifPresent(component -> realm.components().component(component.getId()).remove());
                        } else {
                            realm.identityProviders().get(identityProvider.getId()).remove();
                        }
                    } catch (Exception e) {
                        throw StandardErrorCodes.IDENTITY_PROVIDER_DELETION_FAILED.wrapAsException(identityProvider.getId());
                    }
                    return true;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    /**
     * ADR 0128 : le « Identity Provider Redirector » du flux de navigateur du realm renvoie d'office vers
     * {@code identityProviderId} ({@code null} : plus de renvoi) — {@link KeycloakDefaultIdentityProvider}.
     */
    @Override
    public Mono<Void> redirectByDefault(Tenant tenant, String identityProviderId) {
        return Mono
                .fromCallable(() -> {
                    try {
                        KeycloakDefaultIdentityProvider.apply(this.keycloakAdminClient.realms().realm(tenant.getRealm()), identityProviderId);
                        log.info("Realm du locataire {} : renvoi d'office vers le fournisseur d'identité {}", tenant.getId(),
                                identityProviderId == null ? "(aucun)" : identityProviderId);
                    } catch (RuntimeException e) {
                        log.error("Renvoi d'office vers {} non posé dans le realm du locataire {} ({})", identityProviderId, tenant.getId(),
                                e.getClass().getSimpleName());
                        throw StandardErrorCodes.IDENTITY_PROVIDER_UPDATE_FAILED.wrapAsException(String.valueOf(identityProviderId));
                    }
                    return true;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    /**
     * ADR 0129 : la liaison automatique par adresse des fournisseurs DÉCLARÉS PAR L'EXPLOITANT —
     * {@link KeycloakTrustedBrokerLogin}. Jamais appelé depuis l'API publique.
     */
    @Override
    public Mono<List<String>> convergeEmailLinking(Tenant tenant, Set<String> linked, boolean revokeOthers) {
        return Mono
                .fromCallable(() -> KeycloakTrustedBrokerLogin.converge(this.keycloakAdminClient.realms().realm(tenant.getRealm()),
                        linked, revokeOthers))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Le fournisseur tel que Keycloak le connaît (alias = id) reçoit le nom affiché, l'identifiant et le secret
     * client (2026-10-05) et, depuis le 2026-10-10 (F8.8), sa configuration propre ({@code metadata}) :
     * tout est recalculé sur la configuration EN PLACE, les clés données l'emportent. LDAP : le composant
     * est réécrit de même (DN et mot de passe de liaison, URL, base…). Avant, un PATCH ne touchait que la
     * base : Keycloak gardait l'ancien client, en silence.
     */
    @Override
    public Mono<Void> updateIdentityProvider(Tenant tenant, IdentityProvider identityProvider) {
        return Mono
                .fromCallable(() -> {
                    try {
                        RealmResource realm = this.keycloakAdminClient.realms().realm(tenant.getRealm());
                        if (IdentityProviderTypes.isFederation(identityProvider.getType())) {
                            String realmId = realm.toRepresentation().getId();
                            ComponentRepresentation current = findComponent(realm, realmId, identityProvider.getId())
                                    .orElseThrow(() -> new IllegalStateException("composant absent"));
                            ComponentRepresentation wanted = KeycloakFederation.ldap(identityProvider, realmId);
                            wanted.setId(current.getId());
                            realm.components().component(current.getId()).update(wanted);
                            return true;
                        }
                        IdentityProviderResource resource = realm.identityProviders().get(identityProvider.getId());
                        IdentityProviderRepresentation current = resource.toRepresentation();
                        // ADR 0129 : le document de découverte (ou le descripteur SAML) est RELU — une URL changée
                        // reportait la base, pas les points d'accès importés à la création.
                        Map<String, String> base = new HashMap<>(current.getConfig() == null ? Map.of() : current.getConfig());
                        base.putAll(imported(realm, identityProvider));
                        IdentityProviderRepresentation wanted = KeycloakFederation.identityProvider(identityProvider, base);
                        if (identityProvider.getClientId() == null && current.getConfig() != null) {
                            wanted.getConfig().remove("clientId");
                            Optional.ofNullable(current.getConfig().get("clientId")).ifPresent(v -> wanted.getConfig().put("clientId", v));
                        }
                        if (identityProvider.getClientSecret() == null && current.getConfig() != null) {
                            wanted.getConfig().remove("clientSecret");
                            Optional.ofNullable(current.getConfig().get("clientSecret")).ifPresent(v -> wanted.getConfig().put("clientSecret", v));
                        }
                        wanted.getConfig().values().removeIf(java.util.Objects::isNull);
                        wanted.setInternalId(current.getInternalId());
                        resource.update(wanted);
                    } catch (Exception e) {
                        // jamais le secret dans le journal : la classe de l'erreur seulement
                        log.error("Can not update identity provider {} on {}/{} ({})", identityProvider.getId(), tenant.getName(),
                                tenant.getId(), e.getClass().getSimpleName());
                        throw StandardErrorCodes.IDENTITY_PROVIDER_UPDATE_FAILED.wrapAsException(identityProvider.getId());
                    }
                    return true;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }
}
