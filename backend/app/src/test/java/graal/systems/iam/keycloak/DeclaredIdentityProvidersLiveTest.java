package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.iam.domain.DeclaredIdentityProviders;
import graal.systems.iam.domain.IdentityProviderManager;
import graal.systems.iam.domain.InMemoryIdentityProviderStore;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.AuthenticationExecutionInfoRepresentation;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ADR 0129 (2026-12-17): a DECLARED identity provider, against a REAL Keycloak 26.7.4, through the real API
 * path ({@link IdentityProviderManager} + {@link KeycloakRemoteIdentityProviderRegistryAdapter}, in-memory
 * database). The {@code platform} realm plays Diametral's SSO with a PUBLIC client {@code graal-data} (PKCE
 * S256, as in production); the {@code tenant} realm already has a LOCAL account with the same address, and
 * an "Entra" provider created by hand. The declaration gives:
 * <ul>
 *   <li>the provider created (discovery imported), the default redirector set, the auto-linking flow created and
 *       bound, the Entra one untouched;</li>
 *   <li>a second pass that writes NOTHING — measured by the realm's admin events;</li>
 *   <li>a browser journey: the console goes straight to the SSO, sign-in comes back with a code without ANY page
 *       of the tenant's realm (neither "link account" nor profile review) and the EXISTING account is linked,
 *       none created — the convention secret is ignored by the public client;</li>
 *   <li>the declaration switched to {@code false}: the link is removed, nothing is deleted.</li>
 * </ul>
 * Keycloak listens on the SAME port in the container and on the workstation: the discovery URL imported by
 * Keycloak also works for the test's browser. <strong>Docker required</strong>: without Docker (Tekton CI), the
 * test is SKIPPED — the unit tests {@code DeclaredIdentityProvidersTest},
 * {@code KeycloakTrustedBrokerLoginTest} and {@code EmailLinkingIsOperatorOnlyTest} keep the same promise
 * without a network.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeclaredIdentityProvidersLiveTest {

    static final String SSO = "platform";
    static final String REALM = "tenant";
    static final String APP = "console";
    static final String CALLBACK = "http://localhost/console-callback";
    static final String EMAIL = "jeanne.martin@diametral.example";
    static final String KC_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String PASSWORD = UUID.randomUUID().toString();

    static GenericContainer<?> keycloak;
    static Keycloak admin;
    static String baseUrl;
    static Tenant tenant;
    static InMemoryIdentityProviderStore store;
    static IdentityProviderManager manager;
    static KeycloakRemoteIdentityProviderRegistryAdapter adapter;
    static String localUserId;
    static String alias;

    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent: live proof of the declared providers skipped");
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        keycloak = new GenericContainer<>(KeycloakFederationLiveTest.KEYCLOAK_IMAGE)
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", KC_ADMIN_PASSWORD)
                .withEnv("KC_HEALTH_ENABLED", "true")
                .withCommand("start-dev", "--http-port=" + port)
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(3)));
        keycloak.setPortBindings(List.of(port + ":" + port));
        keycloak.start();
        baseUrl = "http://localhost:" + port;
        admin = KeycloakBuilder.builder().serverUrl(baseUrl).realm("master").clientId("admin-cli")
                .username("admin").password(KC_ADMIN_PASSWORD).build();

        // Diametral's SSO: a PUBLIC client (PKCE S256), a person with a verified address.
        realm(SSO);
        ClientRepresentation broker = new ClientRepresentation();
        broker.setClientId("graal-data");
        broker.setPublicClient(true);
        broker.setStandardFlowEnabled(true);
        broker.setRedirectUris(List.of(baseUrl + "/realms/" + REALM + "/broker/*"));
        broker.setAttributes(new HashMap<>(Map.of("pkce.code.challenge.method", "S256")));
        admin.realm(SSO).clients().create(broker).close();
        admin.realm(SSO).users().create(user("jeanne.martin", true, PASSWORD)).close();

        // The tenant's realm: the console, a LOCAL account with the same address (another user name), the hand-made
        // Entra.
        realm(REALM);
        RealmResource tenantRef = admin.realm(REALM);
        RealmRepresentation events = tenantRef.toRepresentation();
        events.setAdminEventsEnabled(true);
        events.setAdminEventsDetailsEnabled(true);
        tenantRef.update(events);
        ClientRepresentation app = new ClientRepresentation();
        app.setClientId(APP);
        app.setPublicClient(true);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of(CALLBACK));
        tenantRef.clients().create(app).close();
        tenantRef.users().create(user("jeanne", false, UUID.randomUUID().toString())).close();
        localUserId = tenantRef.users().search("jeanne", true).get(0).getId();
        IdentityProviderRepresentation entra = new IdentityProviderRepresentation();
        entra.setAlias("entra");
        entra.setDisplayName("Microsoft Entra (Diametral)");
        entra.setProviderId("oidc");
        entra.setEnabled(true);
        entra.setConfig(new HashMap<>(Map.of("authorizationUrl", "https://login.microsoftonline.com/x/oauth2/v2.0/authorize",
                "tokenUrl", "https://login.microsoftonline.com/x/oauth2/v2.0/token", "clientId", "entra-app", "clientSecret", "true-secret",
                "clientAuthMethod", "client_secret_post")));
        tenantRef.identityProviders().create(entra).close();

        tenant = new Tenant();
        tenant.setId("diametral");
        tenant.setName("diametral");
        tenant.setRealm(REALM);
        store = new InMemoryIdentityProviderStore();
        IdentityProvider entraRow = new IdentityProvider();
        entraRow.setId("entra");
        entraRow.setTenantId("diametral");
        entraRow.setType("oidc");
        entraRow.setName("Microsoft Entra (Diametral)");
        entraRow.setClientId("entra-app");
        entraRow.setClientSecret("true-secret");
        Metadata metadata = new Metadata();
        metadata.set("authorization_url", "https://login.microsoftonline.com/x/oauth2/v2.0/authorize");
        metadata.set("token_url", "https://login.microsoftonline.com/x/oauth2/v2.0/token");
        entraRow.setMetadata(metadata);
        store.of(tenant).put("entra", entraRow);
        adapter = new KeycloakRemoteIdentityProviderRegistryAdapter(admin);
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(call -> call.getArgument(4));
        when(rbac.hasAnyPermissions(any(Tenant.class), anyList())).thenReturn(Mono.just(true));
        manager = new IdentityProviderManager(new DefaultInstantFactory(), store, adapter, rbac);
    }

    static UserRepresentation user(String username, boolean verified, String secret) {
        UserRepresentation user = new UserRepresentation();
        user.setUsername(username);
        user.setEmail(EMAIL);
        user.setFirstName("Jeanne");
        user.setLastName("Martin");
        user.setEnabled(true);
        user.setEmailVerified(verified);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(secret);
        password.setTemporary(false);
        user.setCredentials(List.of(password));
        return user;
    }

    static void realm(String name) {
        RealmRepresentation realm = new RealmRepresentation();
        realm.setRealm(name);
        realm.setEnabled(true);
        admin.realms().create(realm);
    }

    static DeclaredIdentityProviders reconciler(boolean link) {
        TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
        when(tenants.findTenantById(anyString())).thenReturn(Mono.empty());
        when(tenants.findTenants()).thenReturn(Flux.just(tenant));
        String json = """
                [{"tenant": "diametral", "name": "SSO Diametral", "type": "keycloak-oidc", "clientId": "graal-data",
                  "discoveryUrl": "%s/realms/%s/.well-known/openid-configuration", "defaultScope": "openid email profile",
                  "autoRedirect": true, "linkExistingAccountsByEmail": %s}]
                """.formatted(baseUrl, SSO, link);
        return new DeclaredIdentityProviders(manager, adapter, tenants, LeaderElection.ALWAYS, new DefaultInstantFactory(),
                DeclaredIdentityProviders.parse(json), Duration.ofMinutes(5), "");
    }

    @AfterAll
    static void stop() {
        if (admin != null) {
            admin.close();
        }
        if (keycloak != null) {
            keycloak.stop();
        }
    }

    @Test
    @Order(1)
    @DisplayName("first pass: provider created (discovery imported), default redirector set, auto-linking flow created and bound; the Entra intact")
    void firstPassCreatesEverything() {
        admin.realm(REALM).clearAdminEvents();
        List<String> changes = reconciler(true).reconcile().block();

        assertThat(changes).isNotEmpty();
        List<IdentityProvider> declared = store.of(tenant).values().stream().filter(p -> "SSO Diametral".equals(p.getName())).toList();
        assertThat(declared).hasSize(1);
        alias = declared.get(0).getId();
        RealmResource tenantRef = admin.realm(REALM);
        IdentityProviderRepresentation sso = tenantRef.identityProviders().get(alias).toRepresentation();
        assertThat(sso.getDisplayName()).isEqualTo("SSO Diametral");
        assertThat(sso.getProviderId()).isEqualTo("keycloak-oidc");
        assertThat(sso.getConfig()).containsEntry("clientId", "graal-data")
                .containsEntry("defaultScope", "openid email profile")
                .containsEntry("pkceEnabled", "true")
                .containsEntry("authorizationUrl", baseUrl + "/realms/" + SSO + "/protocol/openid-connect/auth");
        assertThat(sso.isTrustEmail()).isTrue();
        assertThat(sso.getFirstBrokerLoginFlowAlias()).isEqualTo(KeycloakTrustedBrokerLogin.FLOW);
        assertThat(KeycloakDefaultIdentityProvider.read(tenantRef)).contains(alias);

        List<AuthenticationExecutionInfoRepresentation> flow = tenantRef.flows().getExecutions(KeycloakTrustedBrokerLogin.FLOW);
        assertThat(flow).extracting(e -> e.getLevel() + ":" + (e.getProviderId() == null ? e.getDisplayName() : e.getProviderId()) + ":" + e.getRequirement())
                .containsExactly("0:idp-create-user-if-unique:ALTERNATIVE", "0:idp-auto-link:ALTERNATIVE");
        assertThat(tenantRef.identityProviders().get(alias).getMappers())
                .anyMatch(m -> KeycloakTrustedBrokerLogin.USERNAME_MAPPER.equals(m.getName()));

        IdentityProviderRepresentation entra = tenantRef.identityProviders().get("entra").toRepresentation();
        assertThat(entra.getFirstBrokerLoginFlowAlias()).isNotEqualTo(KeycloakTrustedBrokerLogin.FLOW);
        assertThat(entra.isTrustEmail()).isNotEqualTo(Boolean.TRUE);
        assertThat(store.of(tenant).get("entra").getClientSecret()).isEqualTo("true-secret");
        assertThat(tenantRef.getAdminEvents()).as("the measurement of writes does see those of the first pass").isNotEmpty();
    }

    @Test
    @Order(2)
    @DisplayName("second pass: no change, NO write (realm admin events empty, database intact)")
    void secondPassWritesNothing() {
        admin.realm(REALM).clearAdminEvents();
        int creates = store.creates;
        int updates = store.updates;

        List<String> changes = reconciler(true).reconcile().block();

        assertThat(changes).isEmpty();
        assertThat(admin.realm(REALM).getAdminEvents()).isEmpty();
        assertThat(store.creates).isEqualTo(creates);
        assertThat(store.updates).isEqualTo(updates);
    }

    @Test
    @Order(3)
    @DisplayName("browser: straight to the SSO, back with a code without any realm page, the EXISTING account linked, none created")
    void theExistingAccountIsLinkedWithoutAnyPrompt() throws Exception {
        List<String> visited = new ArrayList<>();
        String code = login(visited);

        assertThat(code).as("parcours: %s", visited).isNotBlank();
        assertThat(visited.get(1)).as("the console goes straight to the broker, without a realm form")
                .contains("/realms/" + REALM + "/broker/" + alias + "/login");
        List<UserRepresentation> withTheAddress = admin.realm(REALM).users().searchByEmail(EMAIL, true);
        assertThat(withTheAddress).extracting(UserRepresentation::getId).containsExactly(localUserId);
        assertThat(admin.realm(REALM).users().get(localUserId).getFederatedIdentity())
                .anyMatch(link -> alias.equals(link.getIdentityProvider()));
    }

    @Test
    @Order(4)
    @DisplayName("declaration set to false: the linking is removed (default flow, trustEmail false); nothing is deleted")
    void unlinkingRevokesAndDeletesNothing() {
        List<String> changes = reconciler(false).reconcile().block();

        assertThat(changes).anyMatch(c -> c.contains("REMOVED"));
        RealmResource tenantRef = admin.realm(REALM);
        IdentityProviderRepresentation sso = tenantRef.identityProviders().get(alias).toRepresentation();
        assertThat(sso.isTrustEmail()).isFalse();
        assertThat(sso.getFirstBrokerLoginFlowAlias()).isEqualTo("first broker login");
        assertThat(tenantRef.identityProviders().findAll()).extracting(IdentityProviderRepresentation::getAlias).contains(alias, "entra");
        assertThat(tenantRef.flows().getFlows()).anyMatch(f -> KeycloakTrustedBrokerLogin.FLOW.equals(f.getAlias()));
        assertThat(store.of(tenant)).containsKeys(alias, "entra");
        assertThat(store.deletes).isZero();
    }

    /**
     * An authorization request from the console to the tenant's realm, carried through to the code. Only the SSO may
     * display a page (its form): a 200 page from the tenant's realm ("link account", profile review) fails the test.
     */
    static String login(List<String> visited) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        Map<String, String> query = new LinkedHashMap<>(Map.of("client_id", APP, "redirect_uri", CALLBACK, "response_type", "code",
                "scope", "openid", "code_challenge", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "code_challenge_method", "S256"));
        URI next = URI.create(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/auth?" + KeycloakMfaPolicyLiveTest.form(query));
        HttpResponse<String> response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
        for (int step = 0; step < 20; step++) {
            visited.add(next.toString());
            String location = response.headers().firstValue("Location").orElse(null);
            if (response.statusCode() / 100 == 3 && location != null) {
                URI target = next.resolve(location);
                if (target.toString().startsWith(CALLBACK)) {
                    return KeycloakFederationLiveTest.query(target.getRawQuery()).get("code");
                }
                next = target;
                response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
                continue;
            }
            assertThat(response.statusCode()).as("step %d (%s): %s", step, next, response.body()).isEqualTo(200);
            assertThat(next.getPath()).as("unexpected page of the tenant's realm at step %d: %s", step, response.body())
                    .startsWith("/realms/" + SSO + "/");
            Matcher form = KeycloakMfaPolicyLiveTest.FORM.matcher(response.body());
            assertThat(form.find()).as("SSO form at step %d: %s", step, response.body()).isTrue();
            URI action = next.resolve(KeycloakFederationLiveTest.unescape(form.group(1)));
            Map<String, String> fields = new LinkedHashMap<>();
            Matcher input = KeycloakMfaPolicyLiveTest.INPUT.matcher(form.group(2));
            while (input.find()) {
                Map<String, String> attributes = new LinkedHashMap<>();
                Matcher attribute = KeycloakMfaPolicyLiveTest.ATTRIBUTE.matcher(input.group());
                while (attribute.find()) {
                    attributes.put(attribute.group(1).toLowerCase(), KeycloakFederationLiveTest.unescape(attribute.group(2)));
                }
                if (attributes.containsKey("name")) {
                    fields.put(attributes.get("name"), attributes.getOrDefault("value", ""));
                }
            }
            fields.put("username", "jeanne.martin");
            fields.put("password", PASSWORD);
            next = action;
            response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(KeycloakMfaPolicyLiveTest.form(fields))));
        }
        throw new AssertionError("journey not completed in 20 steps: " + visited);
    }
}
