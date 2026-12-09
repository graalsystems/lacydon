package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.MfaPolicy;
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
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F8.8 (2026-10-11) : le double facteur impose par graal dans le realm d'un locataire, contre un VRAI
 * Keycloak 26.7.4 et un vrai parcours de navigateur. L'adaptateur de graal
 * ({@link KeycloakMfaPolicyAdapter}, celui que {@code PUT /mfa-policy} appelle) pose la politique ;
 * le test se connecte ensuite comme un utilisateur :
 * <ul>
 *   <li>{@code ADMINS}/{@code OTP} : l'administratrice doit configurer une application TOTP apres son
 *       mot de passe (code calcule ici, RFC 6238), puis le saisir a la connexion suivante ;
 *       l'utilisateur ordinaire se connecte au mot de passe seul ;</li>
 *   <li>{@code ALL} : l'utilisateur ordinaire doit a son tour configurer le TOTP ;</li>
 *   <li>{@code ALL}/{@code WEBAUTHN} : la page d'enregistrement d'une cle de securite s'affiche ;</li>
 *   <li>{@code OFF} : retour au mot de passe seul, flux de graal supprime.</li>
 * </ul>
 * <strong>Docker requis</strong> : sans Docker (CI Tekton), le test est SAUTE.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KeycloakMfaPolicyLiveTest {

    static final String REALM = "mfa-locataire";
    static final String APP = "mfa-app";
    static final String CALLBACK = "http://localhost/mfa-callback";
    static final String KC_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String PASSWORD = UUID.randomUUID().toString();
    static final String APP_SECRET = UUID.randomUUID().toString();

    static GenericContainer<?> keycloak;
    static Keycloak admin;
    static KeycloakMfaPolicyAdapter adapter;
    static String baseUrl;
    static Tenant tenant;
    static String aliceId;
    static String aliceTotpSecret;

    @BeforeAll
    static void start() {
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent : preuve live du double facteur sautee");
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
        adapter = new KeycloakMfaPolicyAdapter(admin);
        tenant = new Tenant();
        tenant.setId("t-mfa");
        tenant.setRealm(REALM);
        RealmRepresentation realm = new RealmRepresentation();
        realm.setRealm(REALM);
        realm.setEnabled(true);
        admin.realms().create(realm);
        ClientRepresentation app = new ClientRepresentation();
        app.setClientId(APP);
        app.setSecret(APP_SECRET);
        app.setPublicClient(false);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of(CALLBACK));
        admin.realm(REALM).clients().create(app).close();
        aliceId = user("alice");
        user("bob");
        user("carole");
    }

    static String user(String name) {
        UserRepresentation user = new UserRepresentation();
        user.setUsername(name);
        user.setEmail(name + "@mfa.graal.test");
        user.setFirstName(name);
        user.setLastName("Mfa");
        user.setEnabled(true);
        user.setEmailVerified(true);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(PASSWORD);
        password.setTemporary(false);
        user.setCredentials(List.of(password));
        try (var response = admin.realm(REALM).users().create(user)) {
            String location = response.getLocation().getPath();
            return location.substring(location.lastIndexOf('/') + 1);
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

    @Test
    @Order(1)
    @DisplayName("ADMINS / OTP : l'administratrice configure puis saisit son TOTP ; l'utilisateur ordinaire entre au mot de passe seul")
    void administratorsMustUseTotp() throws Exception {
        adapter.applyPolicy(tenant, new MfaPolicy(MfaPolicy.ADMINS, MfaPolicy.OTP, null), List.of(aliceId)).block();
        MfaPolicy read = adapter.findPolicy(tenant).block();
        assertThat(read.policy()).isEqualTo(MfaPolicy.ADMINS);
        assertThat(read.method()).isEqualTo(MfaPolicy.OTP);
        assertThat(read.administrators()).isEqualTo(1);

        Login alice = login("alice");
        assertThat(alice.pagesSeen()).as("configuration TOTP demandee").anyMatch(p -> p.contains("totpSecret"));
        assertThat(alice.code()).as("connexion menee a son terme").isNotBlank();
        aliceTotpSecret = alice.totpSecret();

        Login again = login("alice");
        assertThat(again.pagesSeen()).as("code TOTP demande a la connexion suivante").anyMatch(p -> p.contains("name=\"otp\""));
        assertThat(again.code()).isNotBlank();

        Login bob = login("bob");
        assertThat(bob.pagesSeen()).as("bob : aucun second facteur").noneMatch(p -> p.contains("totpSecret") || p.contains("name=\"otp\""));
        assertThat(bob.code()).isNotBlank();
    }

    @Test
    @Order(2)
    @DisplayName("ALL / OTP : l'utilisateur ordinaire doit a son tour configurer son TOTP")
    void everybodyMustUseTotp() throws Exception {
        adapter.applyPolicy(tenant, new MfaPolicy(MfaPolicy.ALL, MfaPolicy.OTP, null), List.of()).block();
        assertThat(adapter.findPolicy(tenant).block().policy()).isEqualTo(MfaPolicy.ALL);
        Login bob = login("bob");
        assertThat(bob.pagesSeen()).as("configuration TOTP demandee a bob").anyMatch(p -> p.contains("totpSecret"));
        assertThat(bob.code()).isNotBlank();
    }

    @Test
    @Order(3)
    @DisplayName("ALL / WEBAUTHN : la page d'enregistrement d'une cle de securite s'affiche apres le mot de passe")
    void webauthnRegistrationIsRequired() throws Exception {
        adapter.applyPolicy(tenant, new MfaPolicy(MfaPolicy.ALL, MfaPolicy.WEBAUTHN, null), List.of()).block();
        assertThat(adapter.findPolicy(tenant).block().method()).isEqualTo(MfaPolicy.WEBAUTHN);
        // carole n'a encore aucun facteur (bob a configure son TOTP au test precedent).
        String page = passwordStep("carole");
        assertThat(page.toLowerCase()).as("page d'enregistrement WebAuthn").contains("webauthn");
    }

    @Test
    @Order(4)
    @DisplayName("OFF : flux de graal supprime, role retire, plus aucune configuration exigee ; un facteur deja configure reste demande")
    void offRestoresThePasswordOnly() throws Exception {
        // Une configuration demandee et jamais faite, telle que Keycloak la laisse sur le compte quand le
        // formulaire OTP le rencontre sans facteur (OTPFormAuthenticator#setRequiredActions). Posee ici
        // par l'API d'administration : selon la version, WebAuthn la tient dans la session seulement.
        UserRepresentation pending = new UserRepresentation();
        pending.setRequiredActions(List.of(KeycloakMfaPolicyAdapter.CONFIGURE_TOTP));
        admin.realm(REALM).users().get(caroleId()).update(pending);
        assertThat(admin.realm(REALM).users().get(caroleId()).toRepresentation().getRequiredActions())
                .as("en attente avant OFF").containsExactly(KeycloakMfaPolicyAdapter.CONFIGURE_TOTP);
        adapter.applyPolicy(tenant, MfaPolicy.off(), List.of()).block();
        assertThat(adapter.findPolicy(tenant).block().policy()).isEqualTo(MfaPolicy.OFF);
        assertThat(admin.realm(REALM).flows().getFlows()).noneMatch(f -> KeycloakMfaPolicyAdapter.FLOW.equals(f.getAlias()));
        assertThat(admin.realm(REALM).roles().list()).noneMatch(r -> KeycloakMfaPolicyAdapter.ROLE.equals(r.getName())
                && !admin.realm(REALM).roles().get(r.getName()).getUserMembers(0, 10).isEmpty());
        assertThat(admin.realm(REALM).users().get(caroleId()).toRepresentation().getRequiredActions())
                .as("plus rien en attente").isNullOrEmpty();

        Login carole = login("carole");
        assertThat(carole.pagesSeen()).as("carole : mot de passe seul")
                .noneMatch(p -> p.contains("name=\"otp\"") || p.contains("totpSecret") || p.toLowerCase().contains("webauthn"));
        assertThat(carole.code()).isNotBlank();

        // alice a configure un TOTP sous ADMINS : le flux browser de Keycloak le lui demande encore
        // (OTP conditionnel) — graal ne supprime jamais une credential.
        Login alice = login("alice");
        assertThat(alice.pagesSeen()).noneMatch(p -> p.contains("totpSecret"));
        assertThat(alice.code()).isNotBlank();
    }

    static String caroleId() {
        return admin.realm(REALM).users().search("carole", true).getFirst().getId();
    }

    // --- navigateur et TOTP ---------------------------------------------------------------------------

    record Login(String code, List<String> pagesSeen, String totpSecret) {
    }

    static final Pattern FORM = Pattern.compile("<form[^>]*action=\"([^\"]+)\"[^>]*>(.*?)</form>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    static final Pattern INPUT = Pattern.compile("<input[^>]*>", Pattern.CASE_INSENSITIVE);
    static final Pattern ATTRIBUTE = Pattern.compile("(name|value)=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);

    static URI authUri() {
        return URI.create(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/auth?" + form(Map.of(
                "client_id", APP, "redirect_uri", CALLBACK, "response_type", "code", "scope", "openid")));
    }

    /** La page qui suit le mot de passe (sans aller plus loin). */
    static String passwordStep(String username) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        URI next = authUri();
        HttpResponse<String> page = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
        Matcher form = FORM.matcher(page.body());
        assertThat(form.find()).isTrue();
        URI action = next.resolve(KeycloakFederationLiveTest.unescape(form.group(1)));
        HttpResponse<String> after = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("username", username, "password", PASSWORD, "credentialId", "")))));
        while (after.statusCode() / 100 == 3) {
            action = action.resolve(after.headers().firstValue("Location").orElseThrow());
            after = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action).GET());
        }
        return after.body();
    }

    /** Une connexion complete ; les formulaires de configuration et de saisie TOTP sont remplis. */
    static Login login(String username) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        URI next = authUri();
        List<String> pages = new java.util.ArrayList<>();
        String totpSecret = "alice".equals(username) ? aliceTotpSecret : null;
        HttpResponse<String> response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
        for (int step = 0; step < 15; step++) {
            String location = response.headers().firstValue("Location").orElse(null);
            if (response.statusCode() / 100 == 3 && location != null) {
                URI target = next.resolve(location);
                if (target.toString().startsWith(CALLBACK)) {
                    return new Login(KeycloakFederationLiveTest.query(target.getRawQuery()).get("code"), pages, totpSecret);
                }
                next = target;
                response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
                continue;
            }
            assertThat(response.statusCode()).as("etape %d : %s", step, response.body()).isEqualTo(200);
            pages.add(response.body());
            Matcher form = FORM.matcher(response.body());
            assertThat(form.find()).as("formulaire a l'etape %d : %s", step, response.body()).isTrue();
            URI action = next.resolve(KeycloakFederationLiveTest.unescape(form.group(1)));
            Map<String, String> fields = new LinkedHashMap<>();
            Matcher input = INPUT.matcher(form.group(2));
            while (input.find()) {
                Map<String, String> attributes = new LinkedHashMap<>();
                Matcher attribute = ATTRIBUTE.matcher(input.group());
                while (attribute.find()) {
                    attributes.put(attribute.group(1).toLowerCase(), KeycloakFederationLiveTest.unescape(attribute.group(2)));
                }
                if (attributes.containsKey("name")) {
                    fields.put(attributes.get("name"), attributes.getOrDefault("value", ""));
                }
            }
            if (fields.containsKey("password")) {
                fields.put("username", username);
                fields.put("password", PASSWORD);
            }
            if (fields.containsKey("totpSecret")) {
                totpSecret = fields.get("totpSecret");
                fields.put("totp", totp(totpSecret));
                fields.put("userLabel", "graal-test");
            }
            if (fields.containsKey("otp")) {
                assertThat(totpSecret).as("secret TOTP connu pour %s", username).isNotNull();
                fields.put("otp", totp(totpSecret));
            }
            next = action;
            response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
        }
        throw new AssertionError("connexion non terminee en 15 etapes");
    }

    /** RFC 6238 (TOTP, HMAC-SHA1, 30 s, 6 chiffres) sur les octets du secret, comme Keycloak. */
    static long lastCounter = -1;

    static String totp(String secret) throws Exception {
        long counter = System.currentTimeMillis() / 1000 / 30;
        if (counter == lastCounter) {
            // Keycloak refuse un code deja servi : attendre la fenetre suivante.
            Thread.sleep((counter + 1) * 30_000 - System.currentTimeMillis() + 1_000);
            counter = System.currentTimeMillis() / 1000 / 30;
        }
        lastCounter = counter;
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array());
        int offset = hash[hash.length - 1] & 0xf;
        int binary = ((hash[offset] & 0x7f) << 24) | ((hash[offset + 1] & 0xff) << 16) | ((hash[offset + 2] & 0xff) << 8) | (hash[offset + 3] & 0xff);
        return String.format("%06d", binary % 1_000_000);
    }

    static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    @SuppressWarnings("unused")
    static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
