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

    private static final List<String> ENDPOINT_CONFIGURATION = List.of("authorizationUrl", "tokenUrl", "issuer",
            "userInfoUrl", "logoutUrl", "jwksUrl", "useJwksUrl");

    private final Keycloak keycloakAdminClient;

    /**
     * F8.8 (2026-10-10): creates the provider in the tenant's realm according to its type — OIDC
     * or SAML brokering (configuration imported from the discovery document or the descriptor when given),
     * or LDAP / Active Directory federation (storage component, connection TESTED before creation,
     * read-only). Never the secret in a log: the error class only.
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

    /** The configuration imported by Keycloak (OIDC discovery, SAML descriptor), empty without a URL. */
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
        // Does the directory answer, with these credentials? Otherwise nothing is created (explicit 400).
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
        // First import of the accounts: best effort (a login imports the account anyway).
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
                            // The imported accounts go with the component (Keycloak removes them).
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
     * ADR 0128: the "Identity Provider Redirector" of the realm's browser flow automatically redirects to
     * {@code identityProviderId} ({@code null}: no more redirect) — {@link KeycloakDefaultIdentityProvider}.
     */
    @Override
    public Mono<Void> redirectByDefault(Tenant tenant, String identityProviderId) {
        return Mono
                .fromCallable(() -> {
                    try {
                        KeycloakDefaultIdentityProvider.apply(this.keycloakAdminClient.realms().realm(tenant.getRealm()), identityProviderId);
                        log.info("Realm of tenant {}: automatic redirect to identity provider {}", tenant.getId(),
                                identityProviderId == null ? "(none)" : identityProviderId);
                    } catch (RuntimeException e) {
                        log.error("Automatic redirect to {} not set in the realm of tenant {} ({})", identityProviderId, tenant.getId(),
                                e.getClass().getSimpleName());
                        throw StandardErrorCodes.IDENTITY_PROVIDER_UPDATE_FAILED.wrapAsException(String.valueOf(identityProviderId));
                    }
                    return true;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    /**
     * ADR 0129: the automatic linking by address of providers DECLARED BY THE OPERATOR —
     * {@link KeycloakTrustedBrokerLogin}. Never called from the public API.
     */
    @Override
    public Mono<List<String>> convergeEmailLinking(Tenant tenant, Set<String> linked, boolean revokeOthers) {
        return Mono
                .fromCallable(() -> KeycloakTrustedBrokerLogin.converge(this.keycloakAdminClient.realms().realm(tenant.getRealm()),
                        linked, revokeOthers))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The provider as Keycloak knows it (alias = id) receives the display name, the client id and the client
     * secret (2026-10-05) and, since 2026-10-10 (F8.8), its own configuration ({@code metadata}):
     * everything is recomputed on the configuration IN PLACE, the given keys take precedence. LDAP: the component
     * is rewritten likewise (bind DN and password, URL, base…). Before, a PATCH only touched the
     * database: Keycloak silently kept the old client.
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
                                    .orElseThrow(() -> new IllegalStateException("component missing"));
                            ComponentRepresentation wanted = KeycloakFederation.ldap(identityProvider, realmId);
                            wanted.setId(current.getId());
                            realm.components().component(current.getId()).update(wanted);
                            return true;
                        }
                        IdentityProviderResource resource = realm.identityProviders().get(identityProvider.getId());
                        IdentityProviderRepresentation current = resource.toRepresentation();
                        // ADR 0129: the discovery document (or SAML descriptor) is READ AGAIN — a changed URL
                        // carried over to the database, not to the endpoints imported at creation.
                        Map<String, String> base = new HashMap<>(current.getConfig() == null ? Map.of() : current.getConfig());
                        if (IdentityProviderTypes.isOidc(identityProvider.getType())) {
                            // The endpoints come from the discovery document and the provider's own keys, never from
                            // what the realm held: a key removed from the provider must disappear there too.
                            base.keySet().removeAll(ENDPOINT_CONFIGURATION);
                        }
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
                        // never the secret in the log: the error class only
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
