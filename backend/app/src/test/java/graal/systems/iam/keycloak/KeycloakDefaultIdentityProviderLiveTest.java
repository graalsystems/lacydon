package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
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
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0128 (2026-12-17) : le renvoi d'office du realm d'un locataire vers le SSO de son entreprise, contre un
 * VRAI Keycloak 26.7.4 et un vrai parcours de navigateur. Le realm {@code sso-entreprise} joue le SSO de
 * Diametral (un Keycloak, OIDC, client confidentiel) ; le realm {@code locataire} reçoit le fournisseur par
 * l'adaptateur de graal ({@code keycloak-oidc}), puis le renvoi d'office :
 * <ul>
 *   <li>la demande d'autorisation au realm du locataire part DIRECTEMENT vers le SSO (aucune page du realm) ;
 *       la connexion au SSO revient avec un code, et le compte créé porte le nom et l'adresse du SSO ;</li>
 *   <li>{@code kc_idp_hint=admin} (connexion de l'administrateur de la plateforme) l'emporte ;</li>
 *   <li>{@code kc_idp_hint} vide rend le formulaire du realm (accès de secours) ;</li>
 *   <li>le flux du double facteur de graal, recréé, garde le renvoi ; retiré, le formulaire revient.</li>
 * </ul>
 * <strong>Docker requis</strong> : sans Docker (CI Tekton), le test est SAUTE.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KeycloakDefaultIdentityProviderLiveTest {

    static final String SSO = "sso-entreprise";
    static final String ADMIN = "admin-plateforme";
    static final String REALM = "locataire";
    static final String APP = "console";
    static final String CALLBACK = "http://localhost/console-callback";
    static final String BROKER_CLIENT = "graal-data";
    static final String KC_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String PASSWORD = UUID.randomUUID().toString();
    static final String BROKER_SECRET = UUID.randomUUID().toString();

    static GenericContainer<?> keycloak;
    static Keycloak admin;
    static KeycloakRemoteIdentityProviderRegistryAdapter adapter;
    static String baseUrl;
    static Tenant tenant;
    static String ssoAlias;

    @BeforeAll
    static void start() {
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent : preuve live du renvoi d'office sautee");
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
        adapter = new KeycloakRemoteIdentityProviderRegistryAdapter(admin);
        tenant = new Tenant();
        tenant.setId("diametral");
        tenant.setRealm(REALM);

        // Le SSO de l'entreprise : un realm, un client confidentiel pour le courtier, une personne.
        realm(SSO);
        ClientRepresentation broker = new ClientRepresentation();
        broker.setClientId(BROKER_CLIENT);
        broker.setSecret(BROKER_SECRET);
        broker.setPublicClient(false);
        broker.setStandardFlowEnabled(true);
        broker.setRedirectUris(List.of(baseUrl + "/realms/" + REALM + "/broker/*"));
        admin.realm(SSO).clients().create(broker).close();
        UserRepresentation jeanne = new UserRepresentation();
        jeanne.setUsername("jeanne.martin");
        jeanne.setEmail("jeanne.martin@diametral.example");
        jeanne.setFirstName("Jeanne");
        jeanne.setLastName("Martin");
        jeanne.setEnabled(true);
        jeanne.setEmailVerified(true);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(PASSWORD);
        password.setTemporary(false);
        jeanne.setCredentials(List.of(password));
        admin.realm(SSO).users().create(jeanne).close();

        // Le realm du locataire, avec la console et l'IdP caché `admin` de la plateforme.
        realm(ADMIN);
        realm(REALM);
        ClientRepresentation app = new ClientRepresentation();
        app.setClientId(APP);
        app.setPublicClient(true);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of(CALLBACK));
        admin.realm(REALM).clients().create(app).close();
        IdentityProviderRepresentation platform = new IdentityProviderRepresentation();
        platform.setAlias("admin");
        platform.setProviderId("keycloak-oidc");
        platform.setEnabled(true);
        platform.setHideOnLogin(true);
        platform.setConfig(new java.util.HashMap<>(Map.of(
                "authorizationUrl", baseUrl + "/realms/" + ADMIN + "/protocol/openid-connect/auth",
                "tokenUrl", "http://localhost:8080/realms/" + ADMIN + "/protocol/openid-connect/token",
                "clientId", "graal-broker", "clientSecret", "x", "clientAuthMethod", "client_secret_post")));
        admin.realm(REALM).identityProviders().create(platform).close();
    }

    static void realm(String name) {
        RealmRepresentation realm = new RealmRepresentation();
        realm.setRealm(name);
        realm.setEnabled(true);
        admin.realms().create(realm);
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
    @DisplayName("renvoi d'office : la console part DIRECTEMENT vers le SSO, la connexion revient avec un code, le compte porte le nom et l'adresse du SSO")
    void theTenantRealmSendsStraightToTheCompanySso() throws Exception {
        IdentityProvider sso = new IdentityProvider();
        sso.setId(UUID.randomUUID().toString());
        sso.setType("keycloak-oidc");
        sso.setName("SSO Diametral");
        sso.setClientId(BROKER_CLIENT);
        sso.setClientSecret(BROKER_SECRET);
        Metadata metadata = new Metadata();
        // Le navigateur suit l'URL d'autorisation ; Keycloak appelle lui-même l'URL du jeton (adresse interne au conteneur).
        metadata.set("authorization_url", baseUrl + "/realms/" + SSO + "/protocol/openid-connect/auth");
        metadata.set("token_url", "http://localhost:8080/realms/" + SSO + "/protocol/openid-connect/token");
        metadata.set("default_scope", "openid email profile");
        metadata.set("auto_redirect", true);
        sso.setMetadata(metadata);
        adapter.createIdentityProvider(tenant, sso).block();
        adapter.redirectByDefault(tenant, sso.getId()).block();
        ssoAlias = sso.getId();
        assertThat(KeycloakDefaultIdentityProvider.read(admin.realm(REALM))).contains(ssoAlias);

        Journey journey = journey(Map.of(), true);
        assertThat(journey.firstPage()).as("aucune page du realm du locataire avant le SSO").isNull();
        assertThat(journey.visited()).anyMatch(u -> u.startsWith(baseUrl + "/realms/" + SSO + "/protocol/openid-connect/auth"));
        assertThat(journey.code()).as("connexion menée à son terme par le SSO").isNotBlank();

        List<UserRepresentation> users = admin.realm(REALM).users().search("jeanne.martin", true);
        assertThat(users).hasSize(1);
        assertThat(users.get(0).getEmail()).isEqualTo("jeanne.martin@diametral.example");
        assertThat(users.get(0).getFirstName()).isEqualTo("Jeanne");
        assertThat(admin.realm(REALM).users().get(users.get(0).getId()).getFederatedIdentity())
                .anyMatch(link -> ssoAlias.equals(link.getIdentityProvider()));
    }

    @Test
    @Order(2)
    @DisplayName("kc_idp_hint=admin l'emporte (administrateur de la plateforme) ; kc_idp_hint vide rend le formulaire du realm")
    void hintsStillWin() throws Exception {
        Journey platform = journey(Map.of("kc_idp_hint", "admin"), false);
        assertThat(platform.visited()).anyMatch(u -> u.startsWith(baseUrl + "/realms/" + ADMIN + "/protocol/openid-connect/auth"));
        assertThat(platform.visited()).noneMatch(u -> u.contains("/realms/" + SSO + "/"));

        Journey breakGlass = journey(Map.of("kc_idp_hint", ""), false);
        assertThat(breakGlass.firstPage()).as("formulaire du realm du locataire").contains("name=\"password\"");
    }

    @Test
    @Order(3)
    @DisplayName("le flux du double facteur de graal, recréé, garde le renvoi ; politique OFF : toujours")
    void theMfaFlowKeepsTheRedirect() throws Exception {
        KeycloakMfaPolicyAdapter mfa = new KeycloakMfaPolicyAdapter(admin);
        mfa.applyPolicy(tenant, new MfaPolicy(MfaPolicy.ALL, MfaPolicy.OTP, null), List.of()).block();
        assertThat(admin.realm(REALM).toRepresentation().getBrowserFlow()).isEqualTo(KeycloakMfaPolicyAdapter.FLOW);
        assertThat(KeycloakDefaultIdentityProvider.read(admin.realm(REALM))).contains(ssoAlias);
        assertThat(journey(Map.of(), false).visited()).anyMatch(u -> u.startsWith(baseUrl + "/realms/" + SSO + "/protocol/openid-connect/auth"));

        mfa.applyPolicy(tenant, new MfaPolicy(MfaPolicy.OFF, null, null), List.of()).block();
        assertThat(journey(Map.of(), false).visited()).anyMatch(u -> u.startsWith(baseUrl + "/realms/" + SSO + "/protocol/openid-connect/auth"));
    }

    @Test
    @Order(4)
    @DisplayName("renvoi retiré : le formulaire du realm revient ; un second retrait ne change rien")
    void clearingRestoresTheForm() throws Exception {
        adapter.redirectByDefault(tenant, null).block();
        adapter.redirectByDefault(tenant, null).block();
        assertThat(KeycloakDefaultIdentityProvider.read(admin.realm(REALM))).isEmpty();
        assertThat(journey(Map.of(), false).firstPage()).contains("name=\"password\"");
    }

    /** {@code firstPage} : la première page 200 du realm du locataire AVANT tout passage par un autre realm, {@code null} si aucune. */
    record Journey(List<String> visited, String firstPage, String code) {
    }

    /**
     * Une demande d'autorisation de la console au realm du locataire, redirections suivies. {@code login} : le
     * formulaire du SSO est rempli et le parcours mené jusqu'au code ; sinon on s'arrête à la première page.
     */
    static Journey journey(Map<String, String> extra, boolean login) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        Map<String, String> query = new LinkedHashMap<>(Map.of("client_id", APP, "redirect_uri", CALLBACK, "response_type", "code",
                "scope", "openid", "code_challenge", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "code_challenge_method", "S256"));
        query.putAll(extra);
        URI next = URI.create(baseUrl + "/realms/" + REALM + "/protocol/openid-connect/auth?" + KeycloakMfaPolicyLiveTest.form(query));
        List<String> visited = new ArrayList<>();
        String firstPage = null;
        HttpResponse<String> response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
        for (int step = 0; step < 15; step++) {
            visited.add(next.toString());
            String location = response.headers().firstValue("Location").orElse(null);
            if (response.statusCode() / 100 == 3 && location != null) {
                URI target = next.resolve(location);
                if (target.toString().startsWith(CALLBACK)) {
                    return new Journey(visited, firstPage, KeycloakFederationLiveTest.query(target.getRawQuery()).get("code"));
                }
                next = target;
                response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(next).GET());
                continue;
            }
            if (!login && !next.getPath().startsWith("/realms/" + REALM + "/")) {
                // Arrivé chez un AUTRE realm (SSO, plateforme) : c'est ce que le parcours voulait savoir.
                return new Journey(visited, firstPage, null);
            }
            assertThat(response.statusCode()).as("étape %d (%s) : %s", step, next, response.body()).isEqualTo(200);
            boolean leftTheRealm = visited.stream().anyMatch(u -> u.contains("/realms/" + SSO + "/") || u.contains("/realms/" + ADMIN + "/"));
            if (firstPage == null && !leftTheRealm && next.getPath().startsWith("/realms/" + REALM + "/")) {
                firstPage = response.body();
            }
            if (!login) {
                return new Journey(visited, firstPage, null);
            }
            Matcher form = KeycloakMfaPolicyLiveTest.FORM.matcher(response.body());
            assertThat(form.find()).as("formulaire à l'étape %d : %s", step, response.body()).isTrue();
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
            if (fields.containsKey("password")) {
                assertThat(action.getPath()).as("seul le SSO demande un mot de passe").startsWith("/realms/" + SSO + "/");
                fields.put("username", "jeanne.martin");
                fields.put("password", PASSWORD);
            }
            next = action;
            response = KeycloakFederationLiveTest.send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(KeycloakMfaPolicyLiveTest.form(fields))));
        }
        throw new AssertionError("parcours non terminé en 15 étapes : " + visited);
    }
}
