package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.tenant.identity.keycloak.CliClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.representations.idm.CredentialRepresentation;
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

/**
 * Lot KG2b contre un VRAI Keycloak 26.7.4 : le client {@code graal-cli} posé par {@link CliClient#ensure} (le code de la
 * création d'un locataire et de {@code CliClientSync}) donne un jeton d'utilisateur par le DEVICE FLOW (RFC 8628 : code
 * d'appareil, connexion de l'utilisateur dans un navigateur, échange) — {@code azp = graal-cli}, {@code preferred_username},
 * {@code sub}, émetteur du realm, ce que lit {@code TenantBasedReactiveAuthenticationManagerResolver#isCliPath} — et rien
 * d'autre : mot de passe (ROPC), code d'autorisation et client_credentials refusés. Second {@code ensure} : rien à faire.
 * <strong>Docker requis</strong> : sans Docker (CI Tekton), le test est SAUTÉ.
 */
class CliClientDeviceFlowLiveTest {

    static final String REALM = "cli-locataire";
    static final String KC_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String PASSWORD = UUID.randomUUID().toString();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static GenericContainer<?> keycloak;
    static Keycloak admin;
    static String baseUrl;
    static String aliceId;

    @BeforeAll
    static void start() {
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent : preuve live du client de la CLI sautée");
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
        RealmRepresentation realm = new RealmRepresentation();
        realm.setRealm(REALM);
        realm.setEnabled(true);
        admin.realms().create(realm);
        UserRepresentation user = new UserRepresentation();
        user.setUsername("alice");
        user.setEmail("alice@cli.graal.test");
        user.setFirstName("Alice");
        user.setLastName("Cli");
        user.setEnabled(true);
        user.setEmailVerified(true);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(PASSWORD);
        password.setTemporary(false);
        user.setCredentials(List.of(password));
        try (var response = admin.realm(REALM).users().create(user)) {
            String location = response.getLocation().getPath();
            aliceId = location.substring(location.lastIndexOf('/') + 1);
        }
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

    private static HttpResponse<String> post(HttpClient http, String path, Map<String, String> fields) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/" + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(KeycloakFederationLiveTest.form(fields))).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("graal-cli : device flow avec écran de consentement → jeton azp=graal-cli de l'utilisateur ; ROPC, code d'autorisation, client_credentials refusés ; idempotent")
    void deviceFlowOnly() throws Exception {
        assertThat(CliClient.ensure(admin.realm(REALM), "graal-cli")).hasSize(1);
        assertThat(CliClient.ensure(admin.realm(REALM), "graal-cli")).as("second passage").isEmpty();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        // Refused: password, client_credentials, authorization code.
        HttpResponse<String> ropc = post(http, "token", Map.of("grant_type", "password", "client_id", "graal-cli", "username", "alice", "password", PASSWORD));
        assertThat(ropc.statusCode()).as(ropc.body()).isIn(400, 401);
        assertThat(ropc.body()).doesNotContain("access_token");
        HttpResponse<String> cc = post(http, "token", Map.of("grant_type", "client_credentials", "client_id", "graal-cli"));
        assertThat(cc.statusCode()).as(cc.body()).isIn(400, 401);
        assertThat(cc.body()).doesNotContain("access_token");
        HttpResponse<String> code = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/auth?"
                + KeycloakFederationLiveTest.form(Map.of("response_type", "code", "client_id", "graal-cli", "redirect_uri", "http://localhost:4000/cb",
                "scope", "openid")))).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(code.statusCode()).as("code d'autorisation").isEqualTo(400);
        assertThat(code.body()).doesNotContain("name=\"password\"");

        // The device flow: device code, the user signs in in a browser, then the exchange.
        HttpResponse<String> device = post(http, "auth/device", Map.of("client_id", "graal-cli", "scope", "openid"));
        assertThat(device.statusCode()).as(device.body()).isEqualTo(200);
        JsonNode grant = JSON.readTree(device.body());
        String deviceCode = grant.get("device_code").asString();
        HttpResponse<String> pending = post(http, "token", Map.of("grant_type", "urn:ietf:params:oauth:grant-type:device_code", "client_id", "graal-cli",
                "device_code", deviceCode));
        assertThat(pending.body()).contains("authorization_pending");

        Map<String, String> jar = new LinkedHashMap<>();
        URI next = URI.create(grant.get("verification_uri_complete").asString());
        HttpResponse<String> page = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
        boolean consent = false;
        for (int step = 0; step < 8; step++) {
            while (page.statusCode() == 302 || page.statusCode() == 303) {
                next = next.resolve(page.headers().firstValue("Location").orElseThrow());
                page = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
            }
            Matcher form = KeycloakMfaPolicyLiveTest.FORM.matcher(page.body());
            if (!form.find()) {
                break;
            }
            URI action = next.resolve(KeycloakFederationLiveTest.unescape(form.group(1)));
            Map<String, String> fields = new LinkedHashMap<>();
            Matcher input = KeycloakMfaPolicyLiveTest.INPUT.matcher(form.group(2));
            while (input.find()) {
                Matcher attribute = KeycloakMfaPolicyLiveTest.ATTRIBUTE.matcher(input.group());
                String name = null;
                String value = "";
                while (attribute.find()) {
                    if ("name".equalsIgnoreCase(attribute.group(1))) {
                        name = attribute.group(2);
                    } else {
                        value = KeycloakFederationLiveTest.unescape(attribute.group(2));
                    }
                }
                if (name != null) {
                    fields.put(name, value);
                }
            }
            if (fields.containsKey("username")) {
                fields.put("username", "alice");
                fields.put("password", PASSWORD);
            }
            if (fields.containsKey("device_user_code") && fields.get("device_user_code").isEmpty()) {
                fields.put("device_user_code", grant.get("user_code").asString());
            }
            if (page.body().contains("name=\"accept\"")) {
                consent = consent || page.body().contains("tickets Kerberos");
                fields.put("accept", "Yes");
            }
            next = action;
            page = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(KeycloakFederationLiveTest.form(fields))));
        }
        assertThat(consent).as("écran de consentement qui dit ce qui est donné").isTrue();
        // RFC 8628 §3.5: the client polls no faster than `interval` (slow_down otherwise).
        long interval = grant.has("interval") ? grant.get("interval").asLong() : 5;
        HttpResponse<String> token = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            Thread.sleep((interval + 1) * 1000);
            token = post(http, "token", Map.of("grant_type", "urn:ietf:params:oauth:grant-type:device_code", "client_id", "graal-cli",
                    "device_code", deviceCode));
            if (token.statusCode() == 200 || !(token.body().contains("slow_down") || token.body().contains("authorization_pending"))) {
                break;
            }
        }
        assertThat(token.statusCode()).as(token.body() + " / dernière page : " + page.statusCode()).isEqualTo(200);
        String access = JSON.readTree(token.body()).get("access_token").asString();
        JsonNode claims = JSON.readTree(new String(Base64.getUrlDecoder().decode(access.split("\\.")[1]), StandardCharsets.UTF_8));
        assertThat(claims.get("azp").asString()).isEqualTo("graal-cli");
        assertThat(claims.get("preferred_username").asString()).isEqualTo("alice");
        assertThat(claims.get("sub").asString()).isEqualTo(aliceId);
        assertThat(claims.get("iss").asString()).endsWith("/realms/" + REALM);
        assertThat(JSON.readTree(token.body()).has("refresh_token")).as("la CLI renouvelle sa session").isTrue();
    }
}
