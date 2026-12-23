package graal.systems.tenant.identity.keycloak;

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

import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.reactive.Blocking;
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.representations.idm.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KeycloakTenantIdentityAdapter implements TenantIdentityAdapter {

    private final SharedPublicUrlsUtils sharedPublicUrlsUtils;
    private final Keycloak keycloakAdminClient;
    /** The tenant vault (ADR 0015): `proxy` and agent client secrets are sealed in it, never written in clear text. */
    private final TenantSecretStore tenantSecretStore;

    @Value("${keycloak.ui-client-id}")
    private String uiClientId;

    /** The CLI's public client (lot KG2b): {@link CliClient}. Empty: none. */
    @Setter
    @Value("${keycloak.cli-client-id:graal-cli}")
    private String cliClientId;

    @Value("${keycloak.proxy-client-id}")
    private String proxyClientId;

    @Value("${keycloak.federated-client-id}")
    private String federatedClientId;

    @Value("${keycloak.federated-client-secret}")
    private String federatedClientSecret;

    @Value("${keycloak.auth-endpoint:}")
    private String publicEndpoint;

    @Value("${keycloak.backchannel-endpoint:}")
    private String backchannelEndpoint;

    /**
     * Confidential {@code client_credentials} client of the tenant's "graal Application" —
     * the agents' identity ({@code dev/keycloak/README.md} §5, missing point raised by the
     * MCP workstream: "without this step, act 7 has no identity").
     */
    @Setter
    @Value("${keycloak.agent-client-id:graal-agent}")
    private String agentClientId;

    /**
     * Allowed redirect URIs for {@code graal-ui}, as CSV. The legacy code set {@code *}:
     * any URL could receive an authorization code. Empty ⇒ we fall back to
     * {@code *} with a WARNING, so as not to break an unconfigured installation.
     */
    @Setter
    @Value("${keycloak.ui-redirect-uris:}")
    private String uiRedirectUris;

    /**
     * EXACT callbacks (CSV, without {@code /*}) added to the {@code redirectUris} of {@code graal-ui} at creation:
     * those of the MCP server's claude.ai connector. Existing realms receive them from
     * {@code KeycloakRealmSync}. Never added to {@code webOrigins}.
     */
    @Setter
    @Value("${keycloak.ui-extra-redirect-uris:}")
    private String uiExtraRedirectUris;

    /** {@code password} grant (ROPC) on the console's public client. Off by default. */
    @Setter
    @Value("${keycloak.ui-direct-access-grants:false}")
    private boolean uiDirectAccessGrants;

    /**
     * Tenant realm themes. The legacy code hard-coded {@code clarity}: a theme from the old
     * platform, absent from the compose Keycloak 26 as well as from the chart's. Default {@code keycloak}
     * (the native theme); {@code graal} when the theme from {@code web/tools/keycloak-theme} is mounted.
     * What Keycloak 26 does when the referenced theme does not exist is measured in
     * {@code docs/handoff/J3-11.md}.
     */
    @Setter
    @Value("${keycloak.login-theme:keycloak}")
    private String loginTheme;

    @Setter
    @Value("${keycloak.email-theme:keycloak}")
    private String emailTheme;

    @Value("${smtp.password}")
    private String smtpPassword;

    @Value("${smtp.user}")
    private String smtpUsername;

    @Value("${smtp.host}")
    private String smtpHost;

    @Value("${smtp.port}")
    private String smtpPort;

    public Mono<Tenant> createTenant(Tenant tenant) {
        return Blocking.call(() -> {
            if (tenant.getMetadata() == null) {
                tenant.setMetadata(new Metadata());
            }

            try {
                // Create realm
                log.info("Create realm {} for {}/{},", tenant.getRealm(), tenant.getName(), tenant.getId());
                this.keycloakAdminClient.realms().create(mapToRealmRepresentation(tenant));
                // Second review of DK1 (2026-12-07): an account's name is never chosen by the person (including at the first
                // pass through an identity provider) — it becomes the name of their Kerberos principal.
                UsernameNotEditable.ensure(this.keycloakAdminClient.realms().realm(tenant.getRealm()));

                // Create Proxy client
                ClientRepresentation proxyClientRepresentation = createProxyClient();
                this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().create(proxyClientRepresentation);
                log.debug("Create proxy client for {}/{}", tenant.getName(), tenant.getId());
                proxyClientRepresentation = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().findByClientId(this.proxyClientId).get(0);
                ClientResource clientResource = this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().get(proxyClientRepresentation.getId());
                this.tenantSecretStore.sealInto(tenant, "proxy-client-secret", clientResource.getSecret().getValue());

                // Create admin federation
                log.debug("Create admin federation for {}/{}", tenant.getName(), tenant.getId());
                IdentityProviderRepresentation identityProviderRepresentation = createAdminIdentityProvider();
                this.keycloakAdminClient.realms().realm(tenant.getRealm()).identityProviders().create(identityProviderRepresentation);
                PlatformAdminFederation.ensure(this.keycloakAdminClient.realms().realm(tenant.getRealm()), federationEndpoints());

                // Create authentication flow with OTP
                log.debug("Create authentication flow with OTP for {}/{}", tenant.getName(), tenant.getId());
                // 1- create role
                RoleRepresentation roleRepresentation = new RoleRepresentation();
                roleRepresentation.setName("require_otp_role");
                this.keycloakAdminClient.realms().realm(tenant.getRealm()).roles().create(roleRepresentation);
//                AuthenticationFlowRepresentation authenticationFlowRepresentation = new AuthenticationFlowRepresentation();
//                authenticationFlowRepresentation.setAlias("browser_otp_flow");
//                this.keycloakAdminClient.realms().realm(tenant.getRealm()).flows().createFlow(authenticationFlowRepresentation);

                // Create client scope
                log.debug("Create client scope broker_read_token for {}/{}", tenant.getName(), tenant.getId());
                ProtocolMapperRepresentation protocolMapperRepresentation = new ProtocolMapperRepresentation();
                protocolMapperRepresentation.setName("client roles");
                protocolMapperRepresentation.setProtocol("openid-connect");
                protocolMapperRepresentation.setProtocolMapper("oidc-usermodel-client-role-mapper");
                protocolMapperRepresentation.setConfig(Map.of(
                        "id.token.claim", "true",
                        "access.token.claim", "true",
                        "usermodel.clientRoleMapping.clientId", "broker",
                        "multivalued", "true",
                        "userinfo.token.claim", "true"
                ));
                ClientScopeRepresentation clientScopeRepresentation = new ClientScopeRepresentation();
                clientScopeRepresentation.setName("broker_read_token");
                clientScopeRepresentation.setProtocol("openid-connect");
                clientScopeRepresentation.setProtocolMappers(List.of(protocolMapperRepresentation));
                this.keycloakAdminClient.realms().realm(tenant.getRealm()).clientScopes().create(clientScopeRepresentation);

                // Create UI client
                log.debug("Create UI client for {}/{},", tenant.getName(), tenant.getId());
                ClientRepresentation uiClientRepresentation = createUIClient(tenant);
                this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().create(uiClientRepresentation);

                // Lot KG2b (ADR 0114): the CLI's public client, device flow only (CliClient)
                if (this.cliClientId != null && !this.cliClientId.isBlank()) {
                    log.debug("Create CLI client {} for {}/{}", this.cliClientId, tenant.getName(), tenant.getId());
                    CliClient.ensure(this.keycloakAdminClient.realms().realm(tenant.getRealm()), this.cliClientId.trim());
                }

                // Create the tenant's "Application graal" — the identity agents authenticate with
                createAgentClient(tenant);

                // Enable events
                enableEvents(tenant);
            } catch (Exception e) {
                // ┌─ THE FAILURE WAS NOT A FAILURE ────────────────────────────────────────────┐
                // │ Until workstream 11 (2026-09-25) this branch logged and RETURNED the       │
                // │ tenant: Keycloak unreachable, duplicate realm, client refused — the        │
                // │ tenant was still created in the database, with no realm and no clients,    │
                // │ and TenantManager's compensation (which only sees a success) never         │
                // │ triggered. We rethrow, with a code that names the realm and the cause: the │
                // │ compensation deletes what may have been created, and the caller knows why. │
                // └────────────────────────────────────────────────────────────────────────────┘
                log.error("Can not create tenant {}/{}", tenant.getId(), tenant.getRealm(), e);
                throw StandardErrorCodes.IDENTITY_PROVISIONING_FAILED.wrapAsException(tenant.getRealm(), String.valueOf(e.getMessage()));
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void enableEvents(Tenant tenant) {
        RealmEventsConfigRepresentation config = new RealmEventsConfigRepresentation();
        config.setEventsEnabled(true);
        config.setEventsListeners(Arrays.asList("jboss-logging"));
        config.setEnabledEventTypes(Arrays.asList(
                "LOGIN",
                "LOGIN_ERROR",
                "REGISTER",
                "REGISTER_ERROR",
                "LOGOUT",
                "LOGOUT_ERROR",
                "CODE_TO_TOKEN",
                "CODE_TO_TOKEN_ERROR",
                "CLIENT_LOGIN",
                "CLIENT_LOGIN_ERROR",
                "FEDERATED_IDENTITY_LINK",
                "FEDERATED_IDENTITY_LINK_ERROR",
                "REMOVE_FEDERATED_IDENTITY",
                "REMOVE_FEDERATED_IDENTITY_ERROR",
                "UPDATE_EMAIL",
                "UPDATE_EMAIL_ERROR",
                "UPDATE_PROFILE",
                "UPDATE_PROFILE_ERROR",
                "UPDATE_PASSWORD",
                "UPDATE_PASSWORD_ERROR",
                "UPDATE_TOTP",
                "UPDATE_TOTP_ERROR",
                "VERIFY_EMAIL",
                "VERIFY_EMAIL_ERROR",
                "REMOVE_TOTP",
                "REMOVE_TOTP_ERROR",
                "GRANT_CONSENT",
                "GRANT_CONSENT_ERROR",
                "UPDATE_CONSENT",
                "UPDATE_CONSENT_ERROR",
                "REVOKE_GRANT",
                "REVOKE_GRANT_ERROR",
                "SEND_VERIFY_EMAIL",
                "SEND_VERIFY_EMAIL_ERROR",
                "SEND_RESET_PASSWORD",
                "SEND_RESET_PASSWORD_ERROR",
                "SEND_IDENTITY_PROVIDER_LINK",
                "SEND_IDENTITY_PROVIDER_LINK_ERROR",
                "RESET_PASSWORD",
                "RESET_PASSWORD_ERROR",
                "RESTART_AUTHENTICATION",
                "RESTART_AUTHENTICATION_ERROR",
                "IDENTITY_PROVIDER_LINK_ACCOUNT",
                "IDENTITY_PROVIDER_LINK_ACCOUNT_ERROR",
                "IDENTITY_PROVIDER_FIRST_LOGIN",
                "IDENTITY_PROVIDER_FIRST_LOGIN_ERROR",
                "IDENTITY_PROVIDER_POST_LOGIN",
                "IDENTITY_PROVIDER_POST_LOGIN_ERROR",
                "IMPERSONATE",
                "IMPERSONATE_ERROR",
                "CUSTOM_REQUIRED_ACTION",
                "CUSTOM_REQUIRED_ACTION_ERROR",
                "EXECUTE_ACTIONS",
                "EXECUTE_ACTIONS_ERROR",
                "EXECUTE_ACTION_TOKEN",
                "EXECUTE_ACTION_TOKEN_ERROR",
                "CLIENT_REGISTER",
                "CLIENT_REGISTER_ERROR",
                "CLIENT_UPDATE",
                "CLIENT_UPDATE_ERROR",
                "CLIENT_DELETE",
                "CLIENT_DELETE_ERROR",
                "CLIENT_INITIATED_ACCOUNT_LINKING",
                "CLIENT_INITIATED_ACCOUNT_LINKING_ERROR",
                "TOKEN_EXCHANGE",
                "TOKEN_EXCHANGE_ERROR",
                "OAUTH2_DEVICE_AUTH",
                "OAUTH2_DEVICE_AUTH_ERROR",
                "OAUTH2_DEVICE_VERIFY_USER_CODE",
                "OAUTH2_DEVICE_VERIFY_USER_CODE_ERROR",
                "OAUTH2_DEVICE_CODE_TO_TOKEN",
                "OAUTH2_DEVICE_CODE_TO_TOKEN_ERROR",
                "AUTHREQID_TO_TOKEN",
                "AUTHREQID_TO_TOKEN_ERROR",
                "PERMISSION_TOKEN",
                "DELETE_ACCOUNT",
                "DELETE_ACCOUNT_ERROR"
        ));
        config.setAdminEventsEnabled(false);
        config.setAdminEventsDetailsEnabled(false);
        config.setEventsExpiration(2592000L); // 30 days
        this.keycloakAdminClient.realms().realm(tenant.getRealm()).updateRealmEventsConfig(config);
    }

    /**
     * The tenant's "graal Application": a confidential {@code client_credentials} client,
     * with no interactive flow, which gives MCP agents an <strong>identity</strong>.
     *
     * <p>This is the step that {@code dev/keycloak/README.md} §5 did not provide for: provisioning
     * created {@code graal-ui}, {@code proxy}, the broker scope and the identity provider,
     * but nothing for an agent. Without it, act 7 of the demo has no identity.</p>
     *
     * <h2>What it carries, and what it does NOT carry</h2>
     * <p>It carries the {@code tenant} claim, pinned to the tenant's identifier: the
     * token says which tenant it speaks for, the agent does not choose it. It <strong>does not carry</strong>
     * a {@code user} claim — unlike the Applications created by
     * {@code POST /applications}, it acts on behalf of no one. It is therefore classified
     * {@code CLIENT} by the resolver and, since the S3 RBAC fix, it comes into the world with
     * <strong>zero permissions</strong>: it is an explicit assignment
     * ({@code principal_type = 'client'}, {@code principal_id = } its {@code clientId}) that gives it
     * some. "Governed agents" becomes true by construction, not by trust.</p>
     *
     * <p>Its secret is stored in the tenant metadata, like that of the {@code proxy}
     * client — never logged.</p>
     */
    private void createAgentClient(Tenant tenant) {
        log.debug("Create agent client {} for {}/{}", this.agentClientId, tenant.getName(), tenant.getId());
        ClientRepresentation agent = new ClientRepresentation();
        agent.setClientId(this.agentClientId);
        agent.setName("Application graal");
        agent.setDescription("Identity of the MCP agents of this tenant");
        agent.setEnabled(true);
        agent.setPublicClient(false);
        agent.setBearerOnly(false);
        agent.setServiceAccountsEnabled(true);
        agent.setStandardFlowEnabled(false);
        agent.setImplicitFlowEnabled(false);
        agent.setDirectAccessGrantsEnabled(false);
        agent.setAuthorizationServicesEnabled(false);
        agent.setConsentRequired(false);
        agent.setProtocol("openid-connect");
        agent.setNotBefore(0);
        agent.setAttributes(Map.of(
                "use.refresh.tokens", "false",
                "client_credentials.use_refresh_token", "false",
                "oauth2.device.authorization.grant.enabled", "false"
        ));
        agent.setProtocolMappers(List.of(hardcodedTenantMapper(tenant)));

        this.keycloakAdminClient.realms().realm(tenant.getRealm()).clients().create(agent);

        List<ClientRepresentation> created = this.keycloakAdminClient.realms().realm(tenant.getRealm())
                .clients().findByClientId(this.agentClientId);
        if (created.isEmpty()) {
            log.error("Agent client {} was not created on {}/{}", this.agentClientId, tenant.getName(), tenant.getId());
            return;
        }
        ClientResource resource = this.keycloakAdminClient.realms().realm(tenant.getRealm())
                .clients().get(created.get(0).getId());
        tenant.getMetadata().any().put("agent-client-id", this.agentClientId);
        this.tenantSecretStore.sealInto(tenant, "agent-client-secret", resource.getSecret().getValue());
    }

    /** Pins the {@code tenant} claim: the token says which tenant it speaks for. */
    private ProtocolMapperRepresentation hardcodedTenantMapper(Tenant tenant) {
        ProtocolMapperRepresentation mapper = new ProtocolMapperRepresentation();
        mapper.setProtocol("openid-connect");
        mapper.setProtocolMapper("oidc-hardcoded-claim-mapper");
        mapper.setName("tenant");
        Map<String, String> config = new HashMap<>();
        config.put("userinfo.token.claim", "true");
        config.put("id.token.claim", "true");
        config.put("access.token.claim", "true");
        config.put("access.tokenResponse.claim", "false");
        config.put("claim.name", "tenant");
        config.put("claim.value", tenant.getId());
        mapper.setConfig(config);
        return mapper;
    }

    /**
     * Redirect URIs of {@code graal-ui}. The legacy code set {@code *}: any URL
     * could receive an authorization code, and therefore a token. We take
     * {@code keycloak.ui-redirect-uris} when it is set; otherwise we keep the old
     * behavior and SAY so, rather than break an unconfigured installation.
     */
    List<String> uiRedirectUris(Tenant tenant) {
        if (this.uiRedirectUris == null || this.uiRedirectUris.isBlank()) {
            log.warn("keycloak.ui-redirect-uris is not set: realm {} accepts ANY redirect URI for {}",
                    tenant.getRealm(), this.uiClientId);
            return List.of("*");
        }
        return Arrays.stream(this.uiRedirectUris.split(","))
                .map(String::trim)
                .filter(uri -> !uri.isEmpty())
                .map(uri -> uri.endsWith("*") ? uri : (uri.endsWith("/") ? uri + "*" : uri + "/*"))
                .toList();
    }

    /** {@link #uiRedirectUris} plus the additional exact callbacks; the {@code *} wildcard stays alone. */
    List<String> uiRedirectUrisWithExtras(Tenant tenant) {
        List<String> uris = uiRedirectUris(tenant);
        if (uris.equals(List.of("*")) || this.uiExtraRedirectUris == null || this.uiExtraRedirectUris.isBlank()) {
            return uris;
        }
        return java.util.stream.Stream.concat(uris.stream(), Arrays.stream(this.uiExtraRedirectUris.split(","))
                        .map(String::trim).filter(uri -> !uri.isEmpty()))
                .distinct()
                .toList();
    }

    /** Allowed web origins: the same hosts as the redirect URIs, without the path. */
    List<String> uiWebOrigins(Tenant tenant) {
        List<String> uris = uiRedirectUris(tenant);
        if (uris.equals(List.of("*"))) {
            return List.of("*");
        }
        return uris.stream()
                .map(uri -> {
                    int scheme = uri.indexOf("://");
                    int path = scheme < 0 ? -1 : uri.indexOf('/', scheme + 3);
                    return path < 0 ? uri : uri.substring(0, path);
                })
                .distinct()
                .toList();
    }

    ClientRepresentation createUIClient() {
        return createUIClient(new Tenant());
    }

    ClientRepresentation createUIClient(Tenant tenant) {
        ClientRepresentation clientRepresentation = new ClientRepresentation();
        clientRepresentation.setClientId(this.uiClientId);
        clientRepresentation.setEnabled(true);
        clientRepresentation.setPublicClient(true);
        // ROPC on a public client: the legacy code enabled it. Off by default (see the contract of the
        // platform realm, dev/keycloak/README.md §3, where graal-ui only has the code flow).
        clientRepresentation.setDirectAccessGrantsEnabled(this.uiDirectAccessGrants);
        clientRepresentation.setImplicitFlowEnabled(false);
        clientRepresentation.setWebOrigins(uiWebOrigins(tenant));
        clientRepresentation.setRedirectUris(uiRedirectUrisWithExtras(tenant));
        clientRepresentation.setDefaultClientScopes(List.of(
                "acr",
                "broker_read_token",
                "basic",
                "email",
                "profile",
                "roles",
                "web-origins"
        ));
        clientRepresentation.setOptionalClientScopes(List.of(
                "address",
                "microprofile-jwt",
                "offline_access",
                "phone"
        ));
        clientRepresentation.setAttributes(Map.of(
                "exclude.issuer.from.auth.response", "true",
                // PKCE S256 ENFORCED: a public client without PKCE leaves an intercepted authorization
                // code usable. dev/keycloak/README.md §5.2 asks for it explicitly,
                // "which the legacy code did not set".
                "pkce.code.challenge.method", "S256",
                "oauth2.device.authorization.grant.enabled", "false"
        ));
        return clientRepresentation;
    }

    private ClientRepresentation createProxyClient() {
        ClientRepresentation clientRepresentation = new ClientRepresentation();
        clientRepresentation.setEnabled(true);
        clientRepresentation.setBearerOnly(false);
        clientRepresentation.setConsentRequired(false);
        clientRepresentation.setClientId(this.proxyClientId);
        clientRepresentation.setName(this.proxyClientId);
        clientRepresentation.setServiceAccountsEnabled(false);
        clientRepresentation.setStandardFlowEnabled(true);
        clientRepresentation.setImplicitFlowEnabled(false);
        clientRepresentation.setDirectAccessGrantsEnabled(false);
        clientRepresentation.setAuthorizationServicesEnabled(false);
        clientRepresentation.setPublicClient(false);
        clientRepresentation.setProtocol("openid-connect");
        clientRepresentation.setConsentRequired(false);
        clientRepresentation.setNotBefore(0);
        clientRepresentation.setAccess(Map.of("configure", true, "manage", true, "view", true));
        clientRepresentation.setAttributes(Map.of(
                "use.refresh.tokens", "true",
                "client_credentials.use_refresh_token", "false"
        ));
        clientRepresentation.setRedirectUris(Arrays.asList(this.sharedPublicUrlsUtils.all()));

        clientRepresentation.setProtocolMappers(Arrays.asList(oidcGroupMembershipMapper(), oidcAudienceMapper()));
        return clientRepresentation;
    }

    private ProtocolMapperRepresentation oidcGroupMembershipMapper() {
        ProtocolMapperRepresentation protocolMapperRepresentation = new ProtocolMapperRepresentation();
        protocolMapperRepresentation.setProtocol("openid-connect");
        protocolMapperRepresentation.setProtocolMapper("oidc-group-membership-mapper");
        protocolMapperRepresentation.setName("Group Membership");
        Map<String, String> mapperConfig = new HashMap<>();
        mapperConfig.put("full.path", "true");
        mapperConfig.put("id.token.claim", "true");
        mapperConfig.put("access.token.claim", "true");
        mapperConfig.put("userinfo.token.claim", "true");
        mapperConfig.put("claim.name", "groups");
        protocolMapperRepresentation.setConfig(mapperConfig);
        return protocolMapperRepresentation;
    }

    private ProtocolMapperRepresentation oidcAudienceMapper() {
        ProtocolMapperRepresentation protocolMapperRepresentation = new ProtocolMapperRepresentation();
        protocolMapperRepresentation.setProtocol("openid-connect");
        protocolMapperRepresentation.setProtocolMapper("oidc-audience-mapper");
        protocolMapperRepresentation.setName("Audience");
        Map<String, String> mapperConfig = new HashMap<>();
        mapperConfig.put("access.token.claim", "true");
        mapperConfig.put("included.client.audience", "proxy");
        mapperConfig.put("included.custom.audience", "proxy");
        protocolMapperRepresentation.setConfig(mapperConfig);
        return protocolMapperRepresentation;
    }

    @Override
    public Mono<Void> deleteTenant(Tenant tenant) {
        return Mono.fromCallable(() -> {
            log.debug("Delete realm {} for {}/{},", tenant.getRealm(), tenant.getName(), tenant.getId());
            try {
                this.keycloakAdminClient.realms().realm(tenant.getRealm()).remove();
            } catch (Exception e) {
                log.error("Can not delete realm {} for {}/{}", tenant.getRealm(), tenant.getName(), tenant.getId(), e);
            }
            return true;
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * The SMTP of a tenant realm (Keycloak emails: forgotten password, verification). The old
     * {@code // TODO} (2026-10-06) set {@code auth=true} and a host whatever the settings: with an
     * empty {@code GRAAL_SMTP_HOST} ("feature not configured", graal-defaults.yml), every realm got an
     * SMTP with no host, and with a relay without an account (Mailpit, internal relay) Keycloak required an
     * impossible authentication — sending failed at the first "forgotten password". From now on: no
     * host, no SMTP (Keycloak says "not configured"); {@code auth} only with an account;
     * {@code null} for a missing value rather than the empty string ({@code Map.of} already refused {@code null}).
     * The sender remains {@code no-reply@graal.systems}, like the platform's other emails.
     */
    Map<String, String> realmSmtpServer() {
        if (this.smtpHost == null || this.smtpHost.isBlank()) {
            return null;
        }
        boolean auth = this.smtpUsername != null && !this.smtpUsername.isBlank();
        Map<String, String> smtp = new HashMap<>();
        smtp.put("from", "no-reply@graal.systems");
        smtp.put("fromDisplayName", "no-reply@graal.systems");
        smtp.put("host", this.smtpHost.trim());
        if (this.smtpPort != null && !this.smtpPort.isBlank()) {
            smtp.put("port", this.smtpPort.trim());
        }
        smtp.put("ssl", "false");
        smtp.put("starttls", "true");
        smtp.put("auth", String.valueOf(auth));
        if (auth) {
            smtp.put("user", this.smtpUsername);
            smtp.put("password", this.smtpPassword == null ? "" : this.smtpPassword);
        }
        return smtp;
    }

    private RealmRepresentation mapToRealmRepresentation(Tenant tenant) {
        RealmRepresentation realmRepresentation = new RealmRepresentation();
        realmRepresentation.setDisplayName(tenant.getName());
        realmRepresentation.setRealm(tenant.getRealm());
        realmRepresentation.setEnabled(true);
        realmRepresentation.setResetPasswordAllowed(true);
        // D9 (2026-11-15): never self-registration in a tenant realm (users are created by graal-api).
        realmRepresentation.setRegistrationAllowed(false);
        realmRepresentation.setLoginTheme(this.loginTheme);
        realmRepresentation.setEmailTheme(this.emailTheme);
        realmRepresentation.setSmtpServer(realmSmtpServer());
        realmRepresentation.setBruteForceProtected(true);
        realmRepresentation.setFailureFactor(6);
        realmRepresentation.setWaitIncrementSeconds(60);
        realmRepresentation.setQuickLoginCheckMilliSeconds(Long.valueOf(500));
        realmRepresentation.setMinimumQuickLoginWaitSeconds(60);
        realmRepresentation.setMaxFailureWaitSeconds(600);
        realmRepresentation.setMaxDeltaTimeSeconds(300);

//        realmRepresentation.setOtpPolicyAlgorithm("HmacSHA1");
//        realmRepresentation.setOtpPolicyType("totp");
//        realmRepresentation.setOtpPolicyInitialCounter(0);
//        realmRepresentation.setOtpPolicyDigits(6);
//        realmRepresentation.setOtpPolicyLookAheadWindow(1);
//        realmRepresentation.setOtpPolicyPeriod(30);
//        realmRepresentation.setOtpSupportedApplications(List.of("totpAppFreeOTPName", "totpAppGoogleName", "totpAppMicrosoftAuthenticatorName"));
        return realmRepresentation;
    }

    private IdentityProviderRepresentation createAdminIdentityProvider() {
        IdentityProviderRepresentation identityProviderRepresentation = new IdentityProviderRepresentation();
        identityProviderRepresentation.setEnabled(true);
        identityProviderRepresentation.setProviderId("keycloak-oidc");
        // The alias IS the route key of /realms/<realm>/broker/<alias>/token. A constant
        // shared with TenantBasedReactiveAuthenticationManagerResolver, which was looking for
        // "keycloak-admin" (the display name) and therefore got a silent 404.
        identityProviderRepresentation.setAlias(SharedConstants.ADMIN_IDP_ALIAS);
        identityProviderRepresentation.setDisplayName("keycloak-admin");
        identityProviderRepresentation.setUpdateProfileFirstLoginMode("on");
        identityProviderRepresentation.setFirstBrokerLoginFlowAlias("first broker login");
        identityProviderRepresentation.setAddReadTokenRoleOnCreate(false);
        identityProviderRepresentation.setTrustEmail(false);
        identityProviderRepresentation.setStoreToken(true);
        identityProviderRepresentation.setAddReadTokenRoleOnCreate(true);
        identityProviderRepresentation.setAuthenticateByDefault(false);
        identityProviderRepresentation.setHideOnLogin(true);
        identityProviderRepresentation.setConfig(federationEndpoints().config());
        return identityProviderRepresentation;
    }

    private PlatformAdminFederation.Endpoints federationEndpoints() {
        return new PlatformAdminFederation.Endpoints(this.publicEndpoint, this.backchannelEndpoint,
                this.federatedClientId, this.federatedClientSecret);
    }
}
