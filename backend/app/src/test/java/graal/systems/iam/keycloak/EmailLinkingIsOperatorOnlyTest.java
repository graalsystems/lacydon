// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.IdentityProviderTypes;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.iam.domain.IdentityProviderManager;
import graal.systems.iam.json.IdentityProviderMixin;
import graal.systems.iam.port.IdentityProviderManagerInputPort;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR 0129 : la liaison AUTOMATIQUE des comptes existants par adresse (trustEmail + flux
 * {@value KeycloakTrustedBrokerLogin#FLOW}) est une prise de compte sur un fournisseur quelconque. Elle est RÉSERVÉE à
 * la déclaration de l'exploitant : un administrateur de locataire ne peut la poser par AUCUN chemin de l'API publique
 * ({@code POST/PATCH /api/v1/identity-providers}).
 */
class EmailLinkingIsOperatorOnlyTest {

    static final List<String> ATTEMPTS = List.of("trust_email", "trustEmail", "first_broker_login_flow", "first_broker_login_flow_alias",
            "firstBrokerLoginFlowAlias", "link_existing_accounts_by_email", "linkExistingAccountsByEmail");

    static IdentityProvider sso(Map<String, Object> extra) {
        IdentityProvider provider = new IdentityProvider();
        provider.setId("idp-1");
        provider.setType("keycloak-oidc");
        provider.setName("SSO");
        provider.setClientId("c");
        provider.setClientSecret("s");
        Metadata metadata = new Metadata();
        metadata.set("discovery_url", "https://sso.example/realms/x/.well-known/openid-configuration");
        extra.forEach(metadata::set);
        provider.setMetadata(metadata);
        return provider;
    }

    @Test
    @DisplayName("aucune clé de metadata ne la demande : chaque tentative est refusée (400 IDENTITY_PROVIDER_INVALID), en OIDC comme en SAML")
    void noMetadataKeyAsksForIt() {
        for (String key : ATTEMPTS) {
            assertThat(IdentityProviderTypes.problem(sso(Map.of(key, KeycloakTrustedBrokerLogin.FLOW))))
                    .as(key).get().asString().contains("unknown metadata key " + key);
            assertThat(IdentityProviderTypes.OIDC_KEYS).doesNotContain(key);
            assertThat(IdentityProviderTypes.SAML_KEYS).doesNotContain(key);
        }
    }

    @Test
    @DisplayName("ce que l'API envoie à Keycloak porte TOUJOURS trustEmail faux et le flux « first broker login », quoi que dise le corps")
    void whatTheApiSendsIsNeverTrusted() {
        IdentityProviderRepresentation sent = KeycloakFederation.identityProvider(sso(Map.of("trust_email", true,
                "first_broker_login_flow_alias", KeycloakTrustedBrokerLogin.FLOW)), Map.of());
        assertThat(sent.isTrustEmail()).isFalse();
        assertThat(sent.getFirstBrokerLoginFlowAlias()).isEqualTo("first broker login");

        // Une configuration EN PLACE qui porterait le flux de confiance (fournisseur déclaré) ne le transmet pas à un
        // PATCH de l'API : la liaison tombe jusqu'au tour suivant de la réconciliation (le sens sûr).
        IdentityProviderRepresentation patched = KeycloakFederation.identityProvider(sso(Map.of()),
                Map.of("firstBrokerLoginFlowAlias", KeycloakTrustedBrokerLogin.FLOW, "trustEmail", "true"));
        assertThat(patched.isTrustEmail()).isFalse();
        assertThat(patched.getFirstBrokerLoginFlowAlias()).isEqualTo("first broker login");
    }

    @Test
    @DisplayName("le corps JSON de l'API n'a aucun champ pour la porter : des propriétés inconnues ne laissent rien sur le fournisseur")
    void theBodyHasNoFieldForIt() {
        for (Field field : IdentityProvider.class.getDeclaredFields()) {
            String name = field.getName().toLowerCase(Locale.ROOT);
            assertThat(name).as("champ %s", field.getName()).doesNotContain("trust").doesNotContain("link").doesNotContain("flow");
        }
        JsonMapper mapper = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .addMixIn(IdentityProvider.class, IdentityProviderMixin.class).build();
        IdentityProvider body = mapper.readValue("""
                {"type": "keycloak-oidc", "name": "SSO", "client_id": "c", "client_secret": "s",
                 "trust_email": true, "trustEmail": true, "first_broker_login_flow_alias": "graal-trusted-broker-login",
                 "linkExistingAccountsByEmail": true,
                 "metadata": {"discovery_url": "https://sso.example/realms/x/.well-known/openid-configuration"}}
                """, IdentityProvider.class);
        body.setId("idp-1");
        assertThat(IdentityProviderTypes.problem(body)).isEmpty();
        IdentityProviderRepresentation sent = KeycloakFederation.identityProvider(body, Map.of());
        assertThat(sent.isTrustEmail()).isFalse();
        assertThat(sent.getFirstBrokerLoginFlowAlias()).isEqualTo("first broker login");
    }

    @Test
    @DisplayName("le port d'entrée de l'API ne l'expose pas, et le gestionnaire ne l'appelle jamais (création, PATCH, suppression)")
    @SuppressWarnings("unchecked")
    void theApiPathNeverCallsIt() {
        List<String> methods = Arrays.stream(IdentityProviderManagerInputPort.class.getMethods()).map(Method::getName)
                .map(n -> n.toLowerCase(Locale.ROOT)).toList();
        assertThat(methods).noneMatch(n -> n.contains("link") || n.contains("trust"));

        LocalIdentityProviderRepositoryAdapter local = mock(LocalIdentityProviderRepositoryAdapter.class);
        RemoteIdentityProviderRegistryAdapter keycloak = mock(RemoteIdentityProviderRegistryAdapter.class);
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(call -> call.getArgument(4));
        when(local.findIdentityProviders(any())).thenReturn(Flux.empty());
        when(local.createIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(local.updateIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(local.deleteIdentityProviderById(any(), any())).thenReturn(Mono.empty());
        when(local.findIdentityProviderById(any(), any())).thenReturn(Mono.just(sso(Map.of())));
        when(keycloak.createIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(keycloak.updateIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(keycloak.deleteIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(keycloak.redirectByDefault(any(), any())).thenReturn(Mono.empty());
        IdentityProviderManager manager = new IdentityProviderManager(new DefaultInstantFactory(), local, keycloak, rbac);
        Tenant tenant = new Tenant();
        tenant.setId("t");

        manager.createIdentityProvider(tenant, sso(Map.of("auto_redirect", true))).block();
        IdentityProvider renamed = sso(Map.of("default_scope", "openid email"));
        renamed.setName("Renommé");
        manager.updateIdentityProvider(tenant, sso(Map.of()), renamed).block();
        manager.deleteIdentityProviderById(tenant, "idp-1").block();

        verify(keycloak, never()).convergeEmailLinking(any(), any(), anyBoolean());
    }
}
