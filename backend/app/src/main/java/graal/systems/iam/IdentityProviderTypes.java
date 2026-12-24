package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * F8.8 (2026-10-10): the types of identity provider of a tenant and what each requires.
 * Each provider lives in the tenant's Keycloak realm; its own configuration is carried by
 * {@code metadata} (keys in snake_case below), its secret by {@code client_secret} (write-only,
 * sealed in the database, ADR 0015).
 *
 * <table>
 *   <tr><th>type</th><th>Keycloak</th><th>requires</th></tr>
 *   <tr><td>{@code oidc}, {@code keycloak-oidc}</td><td>identity provider (OIDC brokering)</td>
 *       <td>{@code client_id}, {@code client_secret}, and {@code metadata.discovery_url} OR
 *       {@code metadata.authorization_url} + {@code metadata.token_url}</td></tr>
 *   <tr><td>{@code saml}</td><td>identity provider (SAML 2.0 brokering)</td>
 *       <td>{@code metadata.metadata_url} (IdP descriptor) OR {@code metadata.sso_url} +
 *       {@code metadata.entity_id}; {@code metadata.signing_certificate} to verify
 *       signatures</td></tr>
 *   <tr><td>{@code ldap}, {@code active-directory}</td><td>user federation (component
 *       {@code UserStorageProvider} "ldap", read-only)</td>
 *       <td>{@code metadata.connection_url} ({@code ldap://} or {@code ldaps://}),
 *       {@code metadata.users_dn}; {@code client_id} = bind DN, {@code client_secret} = its
 *       password (without them: anonymous bind)</td></tr>
 *   <tr><td>{@code google}, {@code github}, {@code gitlab}, {@code microsoft},
 *       {@code linkedin-openid-connect}</td><td>Keycloak social provider</td>
 *       <td>{@code client_id}, {@code client_secret}</td></tr>
 * </table>
 */
public final class IdentityProviderTypes {

    public static final String OIDC = "oidc";
    public static final String KEYCLOAK_OIDC = "keycloak-oidc";
    public static final String SAML = "saml";
    public static final String LDAP = "ldap";
    public static final String ACTIVE_DIRECTORY = "active-directory";

    /**
     * Keycloak's "social" providers (fixed configuration in Keycloak): {@code client_id} and
     * {@code client_secret} are enough, no {@code metadata} key.
     */
    public static final Set<String> SOCIAL = Set.of("google", "github", "gitlab", "microsoft", "linkedin-openid-connect");

    public static final Set<String> ALL = java.util.stream.Stream.concat(Set.of(OIDC, KEYCLOAK_OIDC, SAML, LDAP, ACTIVE_DIRECTORY).stream(),
            SOCIAL.stream()).collect(java.util.stream.Collectors.toUnmodifiableSet());

    /** The recognized {@code metadata} keys, per family: any other is refused (typo). */
    public static final Set<String> OIDC_KEYS = Set.of("discovery_url", "authorization_url", "token_url", "issuer",
            "jwks_url", "userinfo_url", "logout_url", "default_scope", "sync_mode", "auto_redirect");
    public static final Set<String> SAML_KEYS = Set.of("metadata_url", "sso_url", "slo_url", "entity_id",
            "signing_certificate", "name_id_format", "principal_type", "principal_attribute", "want_assertions_signed",
            "validate_signature", "sync_mode", "auto_redirect");

    /**
     * ADR 0128: {@code metadata.auto_redirect} ({@code true}/{@code false}) — login to the tenant's realm
     * AUTOMATICALLY redirects to this provider (OIDC, SAML or social brokering; never an LDAP federation, which has
     * no
     * login page). Only one per tenant. Absent: false.
     */
    public static final String AUTO_REDIRECT = "auto_redirect";
    public static final Set<String> LDAP_KEYS = Set.of("connection_url", "users_dn", "username_attribute",
            "rdn_attribute", "uuid_attribute", "user_object_classes", "search_scope", "custom_user_filter",
            "start_tls", "sync_period_seconds", "connection_timeout_ms");

    private IdentityProviderTypes() {
    }

    public static boolean isFederation(String type) {
        return LDAP.equals(type) || ACTIVE_DIRECTORY.equals(type);
    }

    /** Is {@code metadata.auto_redirect} true ({@code true} or {@code "true"})? */
    public static boolean autoRedirect(IdentityProvider provider) {
        return config(provider, AUTO_REDIRECT).map(v -> "true".equalsIgnoreCase(v)).orElse(false);
    }

    public static boolean isOidc(String type) {
        return OIDC.equals(type) || KEYCLOAK_OIDC.equals(type);
    }

    /** A {@code metadata} value, trimmed text, empty = absent. */
    public static Optional<String> config(IdentityProvider provider, String key) {
        Metadata metadata = provider.getMetadata();
        if (metadata == null || metadata.any() == null) {
            return Optional.empty();
        }
        Object value = metadata.any().get(key);
        if (value == null) {
            return Optional.empty();
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    /**
     * The shape problem of a provider, empty if it is complete. Checked BEFORE any call to Keycloak
     * (nothing is half created) and AFTER the permission check (sweep of the writes).
     */
    public static Optional<String> problem(IdentityProvider provider) {
        String type = provider.getType();
        if (type == null || type.isBlank()) {
            return Optional.of("type is required (one of " + String.join(", ", ALL.stream().sorted().toList()) + ")");
        }
        if (!ALL.contains(type)) {
            return Optional.of("unsupported type " + type + " (one of " + String.join(", ", ALL.stream().sorted().toList()) + ")");
        }
        Optional<String> redirect = config(provider, AUTO_REDIRECT);
        if (redirect.isPresent() && !Set.of("true", "false").contains(redirect.get().toLowerCase(Locale.ROOT))) {
            return Optional.of("metadata." + AUTO_REDIRECT + " must be true or false");
        }
        if (SOCIAL.contains(type)) {
            if (blank(provider.getClientId()) || blank(provider.getClientSecret())) {
                return Optional.of("client_id and client_secret are required for type " + type);
            }
            return Optional.empty();
        }
        Set<String> allowed = isOidc(type) ? OIDC_KEYS : SAML.equals(type) ? SAML_KEYS : LDAP_KEYS;
        Map<String, Object> metadata = provider.getMetadata() == null ? Map.of() : provider.getMetadata().any();
        for (String key : metadata.keySet()) {
            if (!allowed.contains(key)) {
                return Optional.of("unknown metadata key " + key + " for type " + type
                        + " (allowed: " + String.join(", ", allowed.stream().sorted().toList()) + ")");
            }
        }
        if (isOidc(type)) {
            if (blank(provider.getClientId()) || blank(provider.getClientSecret())) {
                return Optional.of("client_id and client_secret are required for type " + type);
            }
            if (config(provider, "discovery_url").isEmpty()
                    && (config(provider, "authorization_url").isEmpty() || config(provider, "token_url").isEmpty())) {
                return Optional.of("metadata.discovery_url, or metadata.authorization_url and metadata.token_url, are required for type " + type);
            }
            return urls(provider, List.of("discovery_url", "authorization_url", "token_url", "jwks_url", "userinfo_url", "logout_url"), Set.of("https", "http"));
        }
        if (SAML.equals(type)) {
            if (config(provider, "metadata_url").isEmpty() && (config(provider, "sso_url").isEmpty() || config(provider, "entity_id").isEmpty())) {
                return Optional.of("metadata.metadata_url, or metadata.sso_url and metadata.entity_id, are required for type saml");
            }
            Optional<String> principal = config(provider, "principal_type");
            if (principal.isPresent() && !Set.of("SUBJECT", "ATTRIBUTE", "FRIENDLY_ATTRIBUTE").contains(principal.get().toUpperCase(Locale.ROOT))) {
                return Optional.of("metadata.principal_type must be SUBJECT, ATTRIBUTE or FRIENDLY_ATTRIBUTE");
            }
            return urls(provider, List.of("metadata_url", "sso_url", "slo_url"), Set.of("https", "http"));
        }
        // ldap, active-directory
        if (config(provider, "connection_url").isEmpty() || config(provider, "users_dn").isEmpty()) {
            return Optional.of("metadata.connection_url and metadata.users_dn are required for type " + type);
        }
        if (blank(provider.getClientId()) != blank(provider.getClientSecret())) {
            return Optional.of("client_id (bind DN) and client_secret (bind credential) go together for type " + type);
        }
        Optional<String> scope = config(provider, "search_scope");
        if (scope.isPresent() && !Set.of("one", "subtree").contains(scope.get())) {
            return Optional.of("metadata.search_scope must be one or subtree");
        }
        return urls(provider, List.of("connection_url"), Set.of("ldap", "ldaps"));
    }

    private static Optional<String> urls(IdentityProvider provider, List<String> keys, Set<String> schemes) {
        for (String key : keys) {
            Optional<String> value = config(provider, key);
            if (value.isEmpty()) {
                continue;
            }
            try {
                URI uri = URI.create(value.get());
                if (uri.getScheme() == null || !schemes.contains(uri.getScheme().toLowerCase(Locale.ROOT)) || uri.getHost() == null) {
                    return Optional.of("metadata." + key + " must be an absolute " + String.join(" or ", schemes.stream().sorted().toList()) + " URL");
                }
                if (uri.getUserInfo() != null) {
                    return Optional.of("metadata." + key + " must not carry credentials");
                }
            } catch (IllegalArgumentException e) {
                return Optional.of("metadata." + key + " is not a URL");
            }
        }
        return Optional.empty();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
