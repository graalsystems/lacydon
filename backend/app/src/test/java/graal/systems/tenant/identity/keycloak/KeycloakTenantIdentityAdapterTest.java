package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.ProtocolMapperRepresentation;
import org.mockito.ArgumentCaptor;
import org.mockito.Answers;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Le provisionnement d'un realm tenant — etape S3 du plan, contrat dans
 * {@code dev/keycloak/README.md} §5.
 *
 * <p>Trois choses y manquaient, et chacune se voit ici :</p>
 * <ol>
 *   <li><strong>aucun client d'« Application graal »</strong> : pas d'identite pour un agent MCP
 *       (releve par le chantier MCP : « sans ce geste, l'acte 7 n'a pas d'identite ») ;</li>
 *   <li><strong>{@code graal-ui} sans PKCE et avec {@code redirectUris: ["*"]}</strong> — un code
 *       d'autorisation pouvait partir vers n'importe quelle URL ;</li>
 *   <li><strong>l'alias du fournisseur d'identite</strong> etait {@code admin} tandis que le
 *       resolveur d'authentification appelait {@code /broker/keycloak-admin/token} : Keycloak
 *       route sur l'alias, l'appel repondait 404 en silence.</li>
 * </ol>
 */
class KeycloakTenantIdentityAdapterTest {

    private Keycloak keycloak;
    private KeycloakTenantIdentityAdapter adapter;
    private final EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
    private Tenant tenant;

    @BeforeEach
    void before() {
        this.keycloak = mock(Keycloak.class, Answers.RETURNS_DEEP_STUBS);
        // Les secrets des clients sont scelles par le coffre (ADR 0015) : il faut qu'ils existent.
        // Les deep stubs rendent null par defaut, et null n'est pas un secret.
        when(this.keycloak.realms().realm(anyString()).clients().get(any()).getSecret().getValue()).thenReturn("secret-de-test");
        this.adapter = new KeycloakTenantIdentityAdapter(new SharedPublicUrlsUtils(null), this.keycloak, this.store);
        set("uiClientId", "graal-ui");
        set("proxyClientId", "proxy");
        set("federatedClientId", "graal-broker");
        set("federatedClientSecret", "");
        set("smtpHost", "mailpit");
        set("smtpPort", "1025");
        set("smtpUsername", "");
        set("smtpPassword", "");
        this.adapter.setAgentClientId("graal-agent");
        this.adapter.setUiRedirectUris("");
        this.adapter.setUiDirectAccessGrants(false);
        this.adapter.setLoginTheme("keycloak");
        this.adapter.setEmailTheme("keycloak");

        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.tenant.setName("Energie Demo");
        this.tenant.setRealm("energie-demo");
    }

    // --- le client UI ---------------------------------------------------------------------------

    @Test
    @DisplayName("graal-ui impose PKCE S256 et coupe implicit, device et ROPC")
    void theConsoleClientEnforcesPkce() {
        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getAttributes()).containsEntry("pkce.code.challenge.method", "S256");
        assertThat(ui.getAttributes()).containsEntry("oauth2.device.authorization.grant.enabled", "false");
        assertThat(ui.isImplicitFlowEnabled()).isFalse();
        assertThat(ui.isDirectAccessGrantsEnabled()).isFalse();
        assertThat(ui.isPublicClient()).isTrue();
    }

    @Test
    @DisplayName("les URI de redirection sont celles configurees, pas *")
    void redirectUrisAreNarrowedWhenConfigured() {
        this.adapter.setUiRedirectUris("https://app.graal.systems, https://app.dev.graal.systems/");

        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getRedirectUris())
                .containsExactly("https://app.graal.systems/*", "https://app.dev.graal.systems/*");
        assertThat(ui.getWebOrigins())
                .containsExactly("https://app.graal.systems", "https://app.dev.graal.systems");
        assertThat(ui.getRedirectUris()).doesNotContain("*");
    }

    @Test
    @DisplayName("les rappels exacts du connecteur claude.ai s'ajoutent aux redirectUris, sans /* et sans toucher aux webOrigins")
    void extraRedirectUrisAreExactAndLeaveWebOriginsAlone() {
        this.adapter.setUiRedirectUris("https://app.graal.systems");
        this.adapter.setUiExtraRedirectUris("https://claude.ai/api/mcp/auth_callback, https://claude.com/api/mcp/auth_callback");

        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getRedirectUris()).containsExactly("https://app.graal.systems/*",
                "https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback");
        assertThat(ui.getWebOrigins()).containsExactly("https://app.graal.systems");
    }

    @Test
    @DisplayName("sans configuration on garde * — le comportement du legacy, mais dit a voix haute")
    void redirectUrisFallBackToTheLegacyWildcard() {
        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getRedirectUris()).containsExactly("*");
        assertThat(ui.getWebOrigins()).containsExactly("*");
    }

    @Test
    @DisplayName("le grant password reste possible, mais seulement si on le demande")
    void ropcIsOptInOnly() {
        this.adapter.setUiDirectAccessGrants(true);

        assertThat(this.adapter.createUIClient(this.tenant).isDirectAccessGrantsEnabled()).isTrue();
    }

    // --- l'Application graal du locataire --------------------------------------------------------

    @Test
    @DisplayName("createTenant cree l'« Application graal » : client_credentials, aucun flux interactif")
    void theTenantGetsAnAgentIdentity() {
        ClientRepresentation agent = provisionAndCapture("graal-agent");

        assertThat(agent).as("client d'agent cree").isNotNull();
        assertThat(agent.isPublicClient()).isFalse();
        assertThat(agent.isServiceAccountsEnabled()).isTrue();
        assertThat(agent.isStandardFlowEnabled()).isFalse();
        assertThat(agent.isImplicitFlowEnabled()).isFalse();
        assertThat(agent.isDirectAccessGrantsEnabled()).isFalse();
    }

    @Test
    @DisplayName("l'agent porte le locataire, et n'agit pour le compte d'AUCUN utilisateur")
    void theAgentCarriesItsTenantAndImpersonatesNobody() {
        ClientRepresentation agent = provisionAndCapture("graal-agent");

        Map<String, String> tenantClaim = agent.getProtocolMappers().stream()
                .filter(m -> "tenant".equals(m.getName()))
                .map(ProtocolMapperRepresentation::getConfig)
                .findFirst()
                .orElseThrow();
        assertThat(tenantClaim).containsEntry("claim.value", "energie-demo");

        // Pas de revendication `user` : contrairement aux Applications creees par
        // POST /applications, cette identite n'herite des droits de personne. Depuis le correctif
        // RBAC du S3, elle arrive donc avec zero droit, jusqu'a affectation explicite.
        assertThat(agent.getProtocolMappers())
                .extracting(ProtocolMapperRepresentation::getName)
                .doesNotContain("user");
    }

    @Test
    @DisplayName("le secret de l'agent est range dans les metadonnees du locataire, comme celui du proxy")
    void theAgentSecretIsStoredOnTheTenant() {
        provisionAndCapture("graal-agent");

        // ADR 0015 : le secret est SCELLE dans la metadonnee (enc:v1:…), jamais en clair, et la
        // cle est marquee secrete pour que l'API ne la rende pas.
        assertThat(this.tenant.getMetadata().any()).containsEntry("agent-client-id", "graal-agent");
        String sealed = this.tenant.getMetadata().any().get("agent-client-secret").toString();
        assertThat(sealed).startsWith("enc:v2:").doesNotContain("secret-de-test");
        assertThat(this.tenant.getMetadata().isSecret("agent-client-secret")).isTrue();
        assertThat(this.store.open(this.tenant, "agent-client-secret", sealed)).isEqualTo("secret-de-test");
        String proxy = this.tenant.getMetadata().any().get("proxy-client-secret").toString();
        assertThat(proxy).startsWith("enc:v2:");
        assertThat(this.tenant.getMetadata().isSecret("proxy-client-secret")).isTrue();
    }

    // --- le fournisseur d'identite ----------------------------------------------------------------

    @Test
    @DisplayName("l'alias du fournisseur d'identite est celui que le resolveur va chercher")
    void theIdentityProviderAliasMatchesTheBrokerEndpoint() {
        stubClients();
        ArgumentCaptor<IdentityProviderRepresentation> captor =
                ArgumentCaptor.forClass(IdentityProviderRepresentation.class);

        this.adapter.createTenant(this.tenant).block();

        Mockito.verify(this.keycloak.realms().realm("energie-demo").identityProviders())
                .create(captor.capture());
        assertThat(captor.getValue().getAlias()).isEqualTo(SharedConstants.ADMIN_IDP_ALIAS);
        assertThat(captor.getValue().getConfig()).containsEntry("useJwksUrl", "true");
        assertThat(captor.getValue().isStoreToken()).isTrue();
    }

    // --- outillage --------------------------------------------------------------------------------

    private ClientRepresentation provisionAndCapture(String clientId) {
        stubClients();
        this.adapter.createTenant(this.tenant).block();

        ArgumentCaptor<ClientRepresentation> captor = ArgumentCaptor.forClass(ClientRepresentation.class);
        Mockito.verify(this.keycloak.realms().realm("energie-demo").clients(), Mockito.atLeastOnce())
                .create(captor.capture());
        return captor.getAllValues().stream()
                .filter(c -> clientId.equals(c.getClientId()))
                .findFirst()
                .orElse(null);
    }

    private void stubClients() {
        ClientRepresentation existing = new ClientRepresentation();
        existing.setId("internal-uuid");
        when(this.keycloak.realms().realm(anyString()).clients().findByClientId(anyString()))
                .thenReturn(List.of(existing));

        ClientResource resource = mock(ClientResource.class);
        CredentialRepresentation credential = new CredentialRepresentation();
        credential.setValue("secret-de-test");
        when(resource.getSecret()).thenReturn(credential);
        when(this.keycloak.realms().realm(anyString()).clients().get(anyString())).thenReturn(resource);
    }

    // --- le SMTP du realm (l'ancien // TODO, 2026-10-06) --------------------------------------------

    @Test
    @DisplayName("relais sans compte (Mailpit) : SMTP posé, sans authentification ni identifiants")
    void anAnonymousRelayIsNotAuthenticated() {
        Map<String, String> smtp = this.adapter.realmSmtpServer();

        assertThat(smtp).containsEntry("host", "mailpit").containsEntry("port", "1025").containsEntry("auth", "false");
        assertThat(smtp).doesNotContainKeys("user", "password");
    }

    @Test
    @DisplayName("relais authentifié : auth=true, compte et mot de passe transmis")
    void anAuthenticatedRelayCarriesItsAccount() {
        set("smtpUsername", "apikey");
        set("smtpPassword", "mot-de-passe-de-test");

        assertThat(this.adapter.realmSmtpServer()).containsEntry("auth", "true").containsEntry("user", "apikey")
                .containsEntry("password", "mot-de-passe-de-test").containsEntry("starttls", "true");
    }

    @Test
    @DisplayName("SMTP non configuré (GRAAL_SMTP_HOST vide) : le realm n'en reçoit aucun, plus un SMTP sans hôte")
    void noHostNoSmtp() {
        set("smtpHost", "");

        assertThat(this.adapter.realmSmtpServer()).isNull();
    }

    private void set(String field, String value) {
        try {
            var f = KeycloakTenantIdentityAdapter.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(this.adapter, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
