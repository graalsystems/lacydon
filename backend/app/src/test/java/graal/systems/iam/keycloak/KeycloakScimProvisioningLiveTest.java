package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.FederatedIdentityLink;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.admin.client.CreatedResponseUtil;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0121 against a REAL Keycloak (26.7.4, the platform's): what the SCIM server asks of
 * {@link KeycloakRemoteUserRegistryAdapter}, and above all the PROMISE of the ADR — an account provisioned
 * WITHOUT a password and linked to {@code (provider, identity)} is the one opened by the FIRST sign-in through
 * that provider, with no linking step. A second realm plays Microsoft Entra (OIDC broker): its user id (the
 * {@code sub}) takes the role of the objectId that Graph returns to Keycloak.
 *
 * <p>Passwords drawn at random on each run, never written. <strong>Docker required</strong>: without Docker (Tekton
 * CI), the test is SKIPPED, not green.</p>
 */
class KeycloakScimProvisioningLiveTest {

    static final String SP = "scim-tenant";
    static final String IDP = "scim-entra";
    static final String ALIAS = "entra";
    static final String APP = "scim-app";
    static final String CALLBACK = "http://localhost/scim-callback";
    static final String KC_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String IDP_USER_PASSWORD = UUID.randomUUID().toString();
    static final String APP_SECRET = UUID.randomUUID().toString();
    static final String BROKER_SECRET = UUID.randomUUID().toString();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static GenericContainer<?> keycloak;
    static Keycloak admin;
    static KeycloakRemoteUserRegistryAdapter adapter;
    static String baseUrl;
    static Tenant tenant;

    @BeforeAll
    static void start() {
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent: the live proof of SCIM provisioning is skipped");
        keycloak = new GenericContainer<>(KeycloakFederationLiveTest.KEYCLOAK_IMAGE)
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", KC_ADMIN_PASSWORD)
                .withEnv("KC_HEALTH_ENABLED", "true")
                .withCommand("start-dev")
                .withExposedPorts(8080, 9000)
                .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(3)));
        keycloak.start();
        baseUrl = "http://localhost:" + keycloak.getMappedPort(8080);
        admin = KeycloakBuilder.builder().serverUrl(baseUrl).realm("master").clientId("admin-cli")
                .username("admin").password(KC_ADMIN_PASSWORD).build();
        adapter = new KeycloakRemoteUserRegistryAdapter(admin);
        tenant = new Tenant();
        tenant.setId("t-scim");
        tenant.setName("scim");
        tenant.setRealm(SP);
        realms();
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

    /** The tenant's realm (an application, the "entra" OIDC broker) and the realm that plays Entra. */
    static void realms() {
        RealmRepresentation idp = new RealmRepresentation();
        idp.setRealm(IDP);
        idp.setEnabled(true);
        admin.realms().create(idp);
        ClientRepresentation broker = new ClientRepresentation();
        // Not "broker": that client already exists in every realm, as bearer-only.
        broker.setClientId("graal-broker");
        broker.setSecret(BROKER_SECRET);
        broker.setPublicClient(false);
        broker.setStandardFlowEnabled(true);
        broker.setRedirectUris(List.of(baseUrl + "/realms/" + SP + "/broker/" + ALIAS + "/endpoint"));
        admin.realm(IDP).clients().create(broker).close();

        RealmRepresentation sp = new RealmRepresentation();
        sp.setRealm(SP);
        sp.setEnabled(true);
        admin.realms().create(sp);
        ClientRepresentation app = new ClientRepresentation();
        app.setClientId(APP);
        app.setSecret(APP_SECRET);
        app.setPublicClient(false);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of(CALLBACK));
        admin.realm(SP).clients().create(app).close();

        IdentityProviderRepresentation entra = new IdentityProviderRepresentation();
        entra.setAlias(ALIAS);
        entra.setProviderId("oidc");
        entra.setEnabled(true);
        entra.setFirstBrokerLoginFlowAlias("first broker login");
        Map<String, String> config = new LinkedHashMap<>();
        // The browser reaches Keycloak through the published port; Keycloak itself calls its own internal port.
        config.put("authorizationUrl", baseUrl + "/realms/" + IDP + "/protocol/openid-connect/auth");
        config.put("tokenUrl", "http://localhost:8080/realms/" + IDP + "/protocol/openid-connect/token");
        config.put("clientId", "graal-broker");
        config.put("clientSecret", BROKER_SECRET);
        config.put("clientAuthMethod", "client_secret_post");
        config.put("defaultScope", "openid email profile");
        config.put("disableUserInfo", "true");
        config.put("validateSignature", "false");
        config.put("syncMode", "IMPORT");
        entra.setConfig(config);
        admin.realm(SP).identityProviders().create(entra).close();
    }

    /** A person of "the directory" (the realm that plays Entra); returns their id, the role's objectId. */
    static String directoryPerson(String username) {
        UserRepresentation person = new UserRepresentation();
        person.setUsername(username);
        person.setEmail(username + "@entra.graal.test");
        person.setFirstName("Ada");
        person.setLastName("Lovelace");
        person.setEnabled(true);
        person.setEmailVerified(true);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(IDP_USER_PASSWORD);
        password.setTemporary(false);
        person.setCredentials(List.of(password));
        try (var response = admin.realm(IDP).users().create(person)) {
            return CreatedResponseUtil.getCreatedId(response);
        }
    }

    static User user(String username) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@a.test");
        user.setFirstname("Ada");
        user.setLastname("Lovelace");
        user.setMetadata(new Metadata());
        return user;
    }

    @Test
    @DisplayName("account provisioned WITHOUT a password, linked to (entra, objectId): the FIRST sign-in through the broker opens THIS account; disabled, no more sign-in")
    void theFirstSignInOpensTheProvisionedAccount() throws Exception {
        String objectId = directoryPerson("ada");
        User provisioned = adapter.createProvisionedUser(tenant, user("ada.lovelace"), true).block();
        assertThat(provisioned).isNotNull();
        String accountId = provisioned.getRemoteUserId();
        UserRepresentation account = admin.realm(SP).users().get(accountId).toRepresentation();
        assertThat(account.isEnabled()).isTrue();
        assertThat(account.isEmailVerified()).isTrue();
        assertThat(admin.realm(SP).users().get(accountId).credentials()).as("no password").isEmpty();

        adapter.linkFederatedIdentity(tenant, accountId, new FederatedIdentityLink(ALIAS, objectId, "ada")).block();
        assertThat(adapter.findFederatedIdentities(tenant, accountId).collectList().block())
                .containsExactly(new FederatedIdentityLink(ALIAS, objectId, "ada"));

        String code = brokerLogin("ada", IDP_USER_PASSWORD);
        assertThat(code).as("sign-in through the broker").isNotNull();
        assertThat(subjectOf(code)).as("the token is that of the PROVISIONED account").isEqualTo(accountId);
        assertThat(admin.realm(SP).users().search("ada", 0, 10)).as("no second account created").hasSize(1);

        // Entra sends active: false — the account no longer opens. A profile edit does not reactivate it.
        adapter.setEnabled(tenant, accountId, false).block();
        provisioned.setFirstname("Augusta");
        adapter.updateUser(tenant, provisioned).block();
        UserRepresentation disabled = admin.realm(SP).users().get(accountId).toRepresentation();
        assertThat(disabled.isEnabled()).as("updateUser does not reactivate").isFalse();
        assertThat(disabled.getFirstName()).isEqualTo("Augusta");
        assertThat(brokerLogin("ada", IDP_USER_PASSWORD)).as("disabled account: no code").isNull();

        adapter.setEnabled(tenant, accountId, true).block();
        assertThat(admin.realm(SP).users().get(accountId).toRepresentation().isEnabled()).isTrue();
    }

    @Test
    @DisplayName("ADR 0138: an account is active only if it exists, is enabled and so is its realm")
    void isAccountActive() {
        String id = adapter.createProvisionedUser(tenant, user("radia"), true).block().getRemoteUserId();
        assertThat(adapter.isAccountActive(tenant, id).block()).isTrue();

        adapter.setEnabled(tenant, id, false).block();
        assertThat(adapter.isAccountActive(tenant, id).block()).as("disabled account").isFalse();
        adapter.setEnabled(tenant, id, true).block();
        assertThat(adapter.isAccountActive(tenant, id).block()).isTrue();

        assertThat(adapter.isAccountActive(tenant, UUID.randomUUID().toString()).block()).as("no such account").isFalse();

        RealmRepresentation realm = admin.realm(SP).toRepresentation();
        realm.setEnabled(false);
        admin.realm(SP).update(realm);
        try {
            assertThat(adapter.isAccountActive(tenant, id).block()).as("disabled realm").isFalse();
        } finally {
            realm.setEnabled(true);
            admin.realm(SP).update(realm);
        }

        admin.realm(SP).users().get(id).remove();
        assertThat(adapter.isAccountActive(tenant, id).block()).as("deleted account").isFalse();

        Tenant gone = new Tenant();
        gone.setId("t-gone");
        gone.setRealm("no-such-realm");
        assertThat(adapter.isAccountActive(gone, id).block()).as("no such realm").isFalse();
    }

    @Test
    @DisplayName("an identity linked to one account does not link to another (FEDERATED_IDENTITY_TAKEN); a name taken: 409")
    void anIdentityIsLinkedToOneAccount() {
        String objectId = UUID.randomUUID().toString();
        String first = adapter.createProvisionedUser(tenant, user("grace"), true).block().getRemoteUserId();
        String second = adapter.createProvisionedUser(tenant, user("hopper"), true).block().getRemoteUserId();
        adapter.linkFederatedIdentity(tenant, first, new FederatedIdentityLink(ALIAS, objectId, "grace")).block();
        assertThatThrownBy(() -> adapter.linkFederatedIdentity(tenant, second, new FederatedIdentityLink(ALIAS, objectId, "grace")).block())
                .isInstanceOfSatisfying(ConflictException.class, e -> assertThat(e.getError().getCode()).isEqualTo("FEDERATED_IDENTITY_TAKEN"));
        assertThatThrownBy(() -> adapter.linkFederatedIdentity(tenant, first, new FederatedIdentityLink(ALIAS, UUID.randomUUID().toString(), "g")).block())
                .as("an account already linked to this provider").isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> adapter.createProvisionedUser(tenant, user("GRACE"), true).block())
                .isInstanceOf(ConflictException.class);
    }

    @Test
    @DisplayName("adoption: a realm account is found by its name OR its address, ignoring case; nothing for an unknown one")
    void findByUsernameOrEmail() {
        String id = adapter.createProvisionedUser(tenant, user("barbara"), true).block().getRemoteUserId();
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "BARBARA", null).block().getRemoteUserId()).isEqualTo(id);
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "unknown", "Barbara@A.test").block().getRemoteUserId()).isEqualTo(id);
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "unknown", "unknown@a.test").blockOptional()).isEmpty();
        // Two distinct accounts for the name and for the address: no adoption (it would be a gamble).
        User other = user("linus");
        other.setEmail("barbara-bis@a.test");
        adapter.createProvisionedUser(tenant, other, true).block();
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "linus", "barbara@a.test").blockOptional()).isEmpty();
    }

    // --- browser minimal ------------------------------------------------------------------------------------

    /**
     * Sign-in through the {@value #ALIAS} broker ({@code kc_idp_hint}): the form of the realm that plays Entra, then
     * the return to the application. Returns the code, or {@code null} if the journey ends on a page without a form
     * (account disabled).
     */
    static String brokerLogin(String username, String password) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        URI next = URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/auth?" + KeycloakFederationLiveTest.form(Map.of(
                "client_id", APP, "redirect_uri", CALLBACK, "response_type", "code", "scope", "openid", "kc_idp_hint", ALIAS)));
        HttpResponse<String> response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
        boolean credentialsSent = false;
        for (int step = 0; step < 20; step++) {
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
            Matcher form = KeycloakFederationLiveTest.FORM.matcher(response.body());
            if (!form.find() || (credentialsSent && response.body().contains("disabled"))) {
                return null;
            }
            URI action = next.resolve(KeycloakFederationLiveTest.unescape(form.group(1)));
            Map<String, String> fields = new LinkedHashMap<>();
            Matcher input = KeycloakFederationLiveTest.INPUT.matcher(form.group(2));
            while (input.find()) {
                Map<String, String> attributes = new LinkedHashMap<>();
                Matcher attribute = KeycloakFederationLiveTest.ATTRIBUTE.matcher(input.group());
                while (attribute.find()) {
                    attributes.put(attribute.group(1).toLowerCase(), KeycloakFederationLiveTest.unescape(attribute.group(2)));
                }
                if (attributes.containsKey("name")) {
                    fields.put(attributes.get("name"), attributes.getOrDefault("value", ""));
                }
            }
            if (fields.containsKey("password")) {
                if (credentialsSent) {
                    // The form comes back: the sign-in was refused.
                    return null;
                }
                fields.put("username", username);
                fields.put("password", password);
                credentialsSent = true;
            }
            next = action;
            response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(KeycloakFederationLiveTest.form(fields))));
        }
        throw new AssertionError("the broker journey did not complete in 20 steps");
    }

    /** The {@code sub} of the access token that the code gives to the application. */
    static String subjectOf(String code) throws Exception {
        HttpResponse<String> token = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(KeycloakFederationLiveTest.form(Map.of(
                        "grant_type", "authorization_code", "code", code, "redirect_uri", CALLBACK,
                        "client_id", APP, "client_secret", APP_SECRET))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(token.statusCode()).as("%s", token.body()).isEqualTo(200);
        String accessToken = JSON.readTree(token.body()).get("access_token").asString();
        JsonNode claims = JSON.readTree(new String(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), StandardCharsets.UTF_8));
        return claims.get("sub").asString();
    }
}
