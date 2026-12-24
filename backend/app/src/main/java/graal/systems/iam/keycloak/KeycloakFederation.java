package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.IdentityProvider;
import graal.systems.iam.IdentityProviderTypes;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static graal.systems.iam.IdentityProviderTypes.config;

/**
 * F8.8 (2026-10-10): the translation of a graal identity provider into objects of the tenant's Keycloak
 * realm — without any network call, hence testable alone ({@code KeycloakFederationTest}).
 *
 * <ul>
 *   <li>OIDC and SAML: an {@code IdentityProviderRepresentation} (alias = graal id). When
 *       {@code metadata.discovery_url} / {@code metadata.metadata_url} is set, the configuration
 *       imported by Keycloak ({@code identity-provider/import-config}) is the base, and explicit
 *       keys take precedence;</li>
 *   <li>LDAP and Active Directory: a {@code org.keycloak.storage.UserStorageProvider} component
 *       "ldap" NAMED by the graal id, READ-ONLY ({@code editMode READ_ONLY}): graal never
 *       writes to the customer's directory. Users imported on first login, periodic
 *       synchronization if {@code metadata.sync_period_seconds}.</li>
 * </ul>
 */
final class KeycloakFederation {

    static final String USER_STORAGE = "org.keycloak.storage.UserStorageProvider";

    private KeycloakFederation() {
    }

    /** What Keycloak must import from a discovery document or a descriptor, if there is one. */
    static Optional<Map<String, Object>> importRequest(IdentityProvider provider) {
        if (IdentityProviderTypes.isOidc(provider.getType())) {
            return config(provider, "discovery_url").map(url -> Map.of("providerId", "oidc", "fromUrl", url));
        }
        if (IdentityProviderTypes.SAML.equals(provider.getType())) {
            return config(provider, "metadata_url").map(url -> Map.of("providerId", "saml", "fromUrl", url));
        }
        return Optional.empty();
    }

    /** The OIDC, SAML or social provider, on the {@code imported} configuration (empty without an import). */
    static IdentityProviderRepresentation identityProvider(IdentityProvider provider, Map<String, String> imported) {
        IdentityProviderRepresentation representation = new IdentityProviderRepresentation();
        representation.setEnabled(true);
        // keycloak-oidc is the same broker as oidc, with the default values of another Keycloak.
        representation.setProviderId(provider.getType());
        representation.setAlias(provider.getId());
        representation.setDisplayName(provider.getName());
        // The federated account is not reconfigured on first login: the attributes come from the IdP.
        representation.setUpdateProfileFirstLoginMode("off");
        representation.setFirstBrokerLoginFlowAlias("first broker login");
        representation.setAddReadTokenRoleOnCreate(false);
        representation.setTrustEmail(false);
        representation.setStoreToken(false);
        representation.setAuthenticateByDefault(false);
        Map<String, String> configuration = new HashMap<>(imported == null ? Map.of() : imported);
        configuration.put("syncMode", config(provider, "sync_mode").orElse("IMPORT").toUpperCase(Locale.ROOT));
        if (IdentityProviderTypes.SAML.equals(provider.getType())) {
            saml(provider, configuration);
        } else {
            oidc(provider, configuration);
        }
        representation.setConfig(configuration);
        return representation;
    }

    private static void oidc(IdentityProvider provider, Map<String, String> configuration) {
        configuration.put("clientId", provider.getClientId());
        configuration.put("clientSecret", provider.getClientSecret());
        configuration.put("clientAuthMethod", configuration.getOrDefault("clientAuthMethod", "client_secret_post"));
        put(configuration, "authorizationUrl", config(provider, "authorization_url"));
        put(configuration, "tokenUrl", config(provider, "token_url"));
        put(configuration, "issuer", config(provider, "issuer"));
        put(configuration, "userInfoUrl", config(provider, "userinfo_url"));
        put(configuration, "logoutUrl", config(provider, "logout_url"));
        put(configuration, "defaultScope", config(provider, "default_scope"));
        Optional<String> jwks = config(provider, "jwks_url");
        if (jwks.isPresent()) {
            configuration.put("jwksUrl", jwks.get());
        }
        if (configuration.containsKey("jwksUrl")) {
            configuration.put("useJwksUrl", "true");
            configuration.put("validateSignature", "true");
        }
        configuration.putIfAbsent("pkceEnabled", "true");
        configuration.putIfAbsent("pkceMethod", "S256");
    }

    private static void saml(IdentityProvider provider, Map<String, String> configuration) {
        put(configuration, "singleSignOnServiceUrl", config(provider, "sso_url"));
        put(configuration, "singleLogoutServiceUrl", config(provider, "slo_url"));
        put(configuration, "idpEntityId", config(provider, "entity_id"));
        put(configuration, "signingCertificate", config(provider, "signing_certificate"));
        put(configuration, "nameIDPolicyFormat", config(provider, "name_id_format"));
        put(configuration, "principalType", config(provider, "principal_type").map(v -> v.toUpperCase(Locale.ROOT)));
        put(configuration, "principalAttribute", config(provider, "principal_attribute"));
        configuration.putIfAbsent("nameIDPolicyFormat", "urn:oasis:names:tc:SAML:2.0:nameid-format:persistent");
        configuration.putIfAbsent("principalType", "SUBJECT");
        configuration.put("postBindingResponse", "true");
        configuration.put("postBindingAuthnRequest", "true");
        configuration.put("postBindingLogout", "true");
        boolean certificate = configuration.get("signingCertificate") != null && !configuration.get("signingCertificate").isBlank();
        // A signature is verified as soon as the IdP has published (or we have been given) a certificate — otherwise,
        // refusing
        // every unsigned assertion would amount to accepting nothing; the operator asks for it explicitly.
        configuration.put("validateSignature", config(provider, "validate_signature").orElse(String.valueOf(certificate)));
        configuration.put("wantAssertionsSigned", config(provider, "want_assertions_signed").orElse(String.valueOf(certificate)));
    }

    /** The LDAP / Active Directory component, attached to realm {@code realmId}. */
    static ComponentRepresentation ldap(IdentityProvider provider, String realmId) {
        boolean ad = IdentityProviderTypes.ACTIVE_DIRECTORY.equals(provider.getType());
        ComponentRepresentation component = new ComponentRepresentation();
        component.setName(provider.getId());
        component.setProviderId("ldap");
        component.setProviderType(USER_STORAGE);
        component.setParentId(realmId);
        MultivaluedHashMap<String, String> configuration = new MultivaluedHashMap<>();
        configuration.putSingle("enabled", "true");
        configuration.putSingle("priority", "0");
        configuration.putSingle("editMode", "READ_ONLY");
        configuration.putSingle("importEnabled", "true");
        configuration.putSingle("syncRegistrations", "false");
        configuration.putSingle("trustEmail", "false");
        configuration.putSingle("useTruststoreSpi", "always");
        configuration.putSingle("connectionPooling", "true");
        configuration.putSingle("pagination", "true");
        configuration.putSingle("cachePolicy", "DEFAULT");
        configuration.putSingle("vendor", ad ? "ad" : "other");
        configuration.putSingle("connectionUrl", config(provider, "connection_url").orElseThrow());
        configuration.putSingle("usersDn", config(provider, "users_dn").orElseThrow());
        configuration.putSingle("usernameLDAPAttribute", config(provider, "username_attribute").orElse(ad ? "sAMAccountName" : "uid"));
        configuration.putSingle("rdnLDAPAttribute", config(provider, "rdn_attribute").orElse(ad ? "cn" : "uid"));
        configuration.putSingle("uuidLDAPAttribute", config(provider, "uuid_attribute").orElse(ad ? "objectGUID" : "entryUUID"));
        configuration.putSingle("userObjectClasses", config(provider, "user_object_classes")
                .orElse(ad ? "person, organizationalPerson, user" : "inetOrgPerson, organizationalPerson"));
        configuration.putSingle("searchScope", "subtree".equals(config(provider, "search_scope").orElse("one")) ? "2" : "1");
        config(provider, "custom_user_filter").ifPresent(filter -> configuration.putSingle("customUserSearchFilter", filter));
        configuration.putSingle("startTls", config(provider, "start_tls").orElse("false"));
        config(provider, "connection_timeout_ms").ifPresent(timeout -> configuration.putSingle("connectionTimeout", timeout));
        Optional<String> period = config(provider, "sync_period_seconds");
        configuration.putSingle("changedSyncPeriod", period.orElse("-1"));
        configuration.putSingle("fullSyncPeriod", "-1");
        if (provider.getClientId() != null && !provider.getClientId().isBlank()) {
            configuration.putSingle("authType", "simple");
            configuration.putSingle("bindDn", provider.getClientId());
            configuration.putSingle("bindCredential", provider.getClientSecret());
        } else {
            configuration.putSingle("authType", "none");
        }
        component.setConfig(configuration);
        return component;
    }

    private static void put(Map<String, String> configuration, String key, Optional<String> value) {
        value.ifPresent(v -> configuration.put(key, v));
    }
}
