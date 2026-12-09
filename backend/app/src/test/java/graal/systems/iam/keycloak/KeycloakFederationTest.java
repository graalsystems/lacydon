package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.IdentityProviderTypes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.ComponentRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** F8.8 (2026-10-10) : la forme exigee par type, et sa traduction en objets Keycloak, sans reseau. */
class KeycloakFederationTest {

    static IdentityProvider provider(String type, Map<String, Object> config, String clientId, String clientSecret) {
        IdentityProvider provider = new IdentityProvider();
        provider.setId("idp-1");
        provider.setType(type);
        provider.setName("Nom affiche");
        provider.setClientId(clientId);
        provider.setClientSecret(clientSecret);
        Metadata metadata = new Metadata();
        config.forEach(metadata::set);
        provider.setMetadata(metadata);
        return provider;
    }

    @Test
    @DisplayName("forme : chaque type exige ce que Keycloak exige ; cle inconnue, URL sans hote ou avec identifiants refusees")
    void problems() {
        assertThat(IdentityProviderTypes.problem(provider("inconnu", Map.of(), "c", "s"))).get().asString().contains("unsupported type");
        assertThat(IdentityProviderTypes.problem(provider("oidc", Map.of(), "c", "s"))).get().asString().contains("discovery_url");
        assertThat(IdentityProviderTypes.problem(provider("oidc", Map.of("discovery_url", "https://idp.example/.well-known/openid-configuration"), null, "s")))
                .get().asString().contains("client_id");
        assertThat(IdentityProviderTypes.problem(provider("oidc", Map.of("discovery_url", "https://idp.example/.well-known/openid-configuration"), "c", "s"))).isEmpty();
        assertThat(IdentityProviderTypes.problem(provider("saml", Map.of(), null, null))).get().asString().contains("metadata_url");
        assertThat(IdentityProviderTypes.problem(provider("saml", Map.of("sso_url", "https://idp.example/sso", "entity_id", "urn:idp"), null, null))).isEmpty();
        assertThat(IdentityProviderTypes.problem(provider("saml", Map.of("metadata_url", "https://user:pw@idp.example/md"), null, null)))
                .get().asString().contains("credentials");
        assertThat(IdentityProviderTypes.problem(provider("saml", Map.of("metadata_url", "https://idp.example/md", "ssourl", "x"), null, null)))
                .get().asString().contains("unknown metadata key ssourl");
        assertThat(IdentityProviderTypes.problem(provider("ldap", Map.of("connection_url", "http://annuaire"), null, null)))
                .get().asString().contains("users_dn");
        assertThat(IdentityProviderTypes.problem(provider("ldap", Map.of("connection_url", "http://annuaire", "users_dn", "ou=p"), null, null)))
                .get().asString().contains("ldap or ldaps");
        assertThat(IdentityProviderTypes.problem(provider("ldap", Map.of("connection_url", "ldaps://annuaire", "users_dn", "ou=p"), "cn=admin", null)))
                .get().asString().contains("go together");
        assertThat(IdentityProviderTypes.problem(provider("active-directory", Map.of("connection_url", "ldaps://ad.example:636", "users_dn", "ou=p"), "cn=svc", "pw"))).isEmpty();
        assertThat(IdentityProviderTypes.problem(provider("github", Map.of(), "c", "s"))).isEmpty();
    }

    @Test
    @DisplayName("SAML : signature verifiee des qu'un certificat est la ; l'import est la base, les cles explicites l'emportent")
    void saml() {
        IdentityProviderRepresentation saml = KeycloakFederation.identityProvider(provider("saml",
                Map.of("sso_url", "https://idp.example/sso", "entity_id", "urn:idp", "signing_certificate", "MIIC"), null, null),
                Map.of("singleSignOnServiceUrl", "https://importe/sso", "nameIDPolicyFormat", "importe"));
        assertThat(saml.getAlias()).isEqualTo("idp-1");
        assertThat(saml.getConfig()).containsEntry("singleSignOnServiceUrl", "https://idp.example/sso")
                .containsEntry("idpEntityId", "urn:idp")
                .containsEntry("validateSignature", "true").containsEntry("wantAssertionsSigned", "true")
                .containsEntry("nameIDPolicyFormat", "importe")
                .containsEntry("postBindingResponse", "true");
        assertThat(KeycloakFederation.importRequest(provider("saml", Map.of("metadata_url", "https://idp.example/md"), null, null)))
                .contains(Map.of("providerId", "saml", "fromUrl", "https://idp.example/md"));
    }

    @Test
    @DisplayName("LDAP et AD : composant de stockage en LECTURE SEULE, attributs par defaut selon l'annuaire, liaison simple ou anonyme")
    void ldap() {
        ComponentRepresentation ad = KeycloakFederation.ldap(provider("active-directory",
                Map.of("connection_url", "ldaps://ad.example:636", "users_dn", "OU=Users,DC=ex", "search_scope", "subtree"), "CN=svc", "pw"), "realm-id");
        assertThat(ad.getName()).isEqualTo("idp-1");
        assertThat(ad.getParentId()).isEqualTo("realm-id");
        assertThat(ad.getProviderType()).isEqualTo(KeycloakFederation.USER_STORAGE);
        assertThat(ad.getConfig().getFirst("editMode")).isEqualTo("READ_ONLY");
        assertThat(ad.getConfig().getFirst("vendor")).isEqualTo("ad");
        assertThat(ad.getConfig().getFirst("usernameLDAPAttribute")).isEqualTo("sAMAccountName");
        assertThat(ad.getConfig().getFirst("uuidLDAPAttribute")).isEqualTo("objectGUID");
        assertThat(ad.getConfig().getFirst("searchScope")).isEqualTo("2");
        assertThat(ad.getConfig().getFirst("authType")).isEqualTo("simple");
        assertThat(ad.getConfig().getFirst("bindDn")).isEqualTo("CN=svc");

        ComponentRepresentation anonymous = KeycloakFederation.ldap(provider("ldap",
                Map.of("connection_url", "ldap://annuaire", "users_dn", "ou=people"), null, null), "realm-id");
        assertThat(anonymous.getConfig().getFirst("authType")).isEqualTo("none");
        assertThat(anonymous.getConfig().containsKey("bindCredential")).isFalse();
        assertThat(anonymous.getConfig().getFirst("usernameLDAPAttribute")).isEqualTo("uid");
    }
}
