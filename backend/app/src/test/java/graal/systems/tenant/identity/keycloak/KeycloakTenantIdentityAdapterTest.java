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
 * The provisioning of a tenant realm — step S3 of the plan, contract in
 * {@code dev/keycloak/README.md} §5.
 *
 * <p>Three things were missing there, and each shows here:</p>
 * <ol>
 *   <li><strong>no "graal Application" client</strong>: no identity for an MCP agent
 *       (noted by the MCP workstream: "without this gesture, act 7 has no identity");</li>
 *   <li><strong>{@code graal-ui} without PKCE and with {@code redirectUris: ["*"]}</strong> — an
 *       authorization code could go to any URL;</li>
 *   <li><strong>the identity provider alias</strong> was {@code admin} while the
 *       authentication resolver called {@code /broker/keycloak-admin/token}: Keycloak
 *       routes on the alias, the call silently returned 404.</li>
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
        // The client secrets are sealed by the vault (ADR 0015): they must exist.
        // Deep stubs return null by default, and null is not a secret.
        when(this.keycloak.realms().realm(anyString()).clients().get(any()).getSecret().getValue()).thenReturn("test-secret");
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

    // --- the UI client --------------------------------------------------------------------------

    @Test
    @DisplayName("graal-ui enforces PKCE S256 and disables implicit, device and ROPC")
    void theConsoleClientEnforcesPkce() {
        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getAttributes()).containsEntry("pkce.code.challenge.method", "S256");
        assertThat(ui.getAttributes()).containsEntry("oauth2.device.authorization.grant.enabled", "false");
        assertThat(ui.isImplicitFlowEnabled()).isFalse();
        assertThat(ui.isDirectAccessGrantsEnabled()).isFalse();
        assertThat(ui.isPublicClient()).isTrue();
    }

    @Test
    @DisplayName("the redirect URIs are the configured ones, not *")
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
    @DisplayName("the exact callbacks of the claude.ai connector are added to redirectUris, without /* and without touching webOrigins")
    void extraRedirectUrisAreExactAndLeaveWebOriginsAlone() {
        this.adapter.setUiRedirectUris("https://app.graal.systems");
        this.adapter.setUiExtraRedirectUris("https://claude.ai/api/mcp/auth_callback, https://claude.com/api/mcp/auth_callback");

        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getRedirectUris()).containsExactly("https://app.graal.systems/*",
                "https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback");
        assertThat(ui.getWebOrigins()).containsExactly("https://app.graal.systems");
    }

    @Test
    @DisplayName("without configuration we keep * — the legacy behavior, but said out loud")
    void redirectUrisFallBackToTheLegacyWildcard() {
        ClientRepresentation ui = this.adapter.createUIClient(this.tenant);

        assertThat(ui.getRedirectUris()).containsExactly("*");
        assertThat(ui.getWebOrigins()).containsExactly("*");
    }

    @Test
    @DisplayName("the password grant remains possible, but only if requested")
    void ropcIsOptInOnly() {
        this.adapter.setUiDirectAccessGrants(true);

        assertThat(this.adapter.createUIClient(this.tenant).isDirectAccessGrantsEnabled()).isTrue();
    }

    // --- the tenant's graal Application ---------------------------------------------------------

    @Test
    @DisplayName("createTenant creates the 'graal Application': client_credentials, no interactive flow")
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
    @DisplayName("the agent carries the tenant, and acts on behalf of NO user")
    void theAgentCarriesItsTenantAndImpersonatesNobody() {
        ClientRepresentation agent = provisionAndCapture("graal-agent");

        Map<String, String> tenantClaim = agent.getProtocolMappers().stream()
                .filter(m -> "tenant".equals(m.getName()))
                .map(ProtocolMapperRepresentation::getConfig)
                .findFirst()
                .orElseThrow();
        assertThat(tenantClaim).containsEntry("claim.value", "energie-demo");

        // No `user` claim: unlike Applications created by
        // POST /applications, this identity inherits nobody's permissions. Since the
        // S3 RBAC fix, it therefore arrives with zero permission, until explicit assignment.
        assertThat(agent.getProtocolMappers())
                .extracting(ProtocolMapperRepresentation::getName)
                .doesNotContain("user");
    }

    @Test
    @DisplayName("the agent secret is stored in the tenant metadata, like the proxy's")
    void theAgentSecretIsStoredOnTheTenant() {
        provisionAndCapture("graal-agent");

        // ADR 0015: the secret is SEALED in the metadata (enc:v1:…), never in clear, and the
        // key is marked secret so that the API does not return it.
        assertThat(this.tenant.getMetadata().any()).containsEntry("agent-client-id", "graal-agent");
        String sealed = this.tenant.getMetadata().any().get("agent-client-secret").toString();
        assertThat(sealed).startsWith("enc:v2:").doesNotContain("test-secret");
        assertThat(this.tenant.getMetadata().isSecret("agent-client-secret")).isTrue();
        assertThat(this.store.open(this.tenant, "agent-client-secret", sealed)).isEqualTo("test-secret");
        String proxy = this.tenant.getMetadata().any().get("proxy-client-secret").toString();
        assertThat(proxy).startsWith("enc:v2:");
        assertThat(this.tenant.getMetadata().isSecret("proxy-client-secret")).isTrue();
    }

    // --- the identity provider ------------------------------------------------------------------

    @Test
    @DisplayName("the identity provider alias is the one the resolver looks for")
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

    // --- tooling --------------------------------------------------------------------------------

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
        credential.setValue("test-secret");
        when(resource.getSecret()).thenReturn(credential);
        when(this.keycloak.realms().realm(anyString()).clients().get(anyString())).thenReturn(resource);
    }

    // --- the realm's SMTP (the old // TODO, 2026-10-06) ------------------------------------------

    @Test
    @DisplayName("relay without account (Mailpit): SMTP set, without authentication or credentials")
    void anAnonymousRelayIsNotAuthenticated() {
        Map<String, String> smtp = this.adapter.realmSmtpServer();

        assertThat(smtp).containsEntry("host", "mailpit").containsEntry("port", "1025").containsEntry("auth", "false");
        assertThat(smtp).doesNotContainKeys("user", "password");
    }

    @Test
    @DisplayName("authenticated relay: auth=true, account and password passed")
    void anAuthenticatedRelayCarriesItsAccount() {
        set("smtpUsername", "apikey");
        set("smtpPassword", "test-password");

        assertThat(this.adapter.realmSmtpServer()).containsEntry("auth", "true").containsEntry("user", "apikey")
                .containsEntry("password", "test-password").containsEntry("starttls", "true");
    }

    @Test
    @DisplayName("SMTP not configured (GRAAL_SMTP_HOST empty): the realm receives none, no more SMTP without host")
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
