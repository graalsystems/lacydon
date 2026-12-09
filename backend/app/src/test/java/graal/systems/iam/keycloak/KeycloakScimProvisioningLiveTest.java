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
 * ADR 0121 contre un VRAI Keycloak (26.7.4, celui de la plateforme) : ce que le serveur SCIM demande à
 * {@link KeycloakRemoteUserRegistryAdapter}, et surtout la PROMESSE de l'ADR — un compte provisionné SANS mot de passe
 * et lié à {@code (fournisseur, identité)} est celui qu'ouvre la PREMIÈRE connexion par ce fournisseur, sans étape de
 * liaison. Un second realm joue Microsoft Entra (courtier OIDC) : son identifiant d'utilisateur (le {@code sub}) tient
 * le rôle de l'objectId que Graph rend à Keycloak.
 *
 * <p>Mots de passe tirés au hasard à chaque exécution, jamais écrits. <strong>Docker requis</strong> : sans Docker (CI
 * Tekton), le test est SAUTÉ, pas vert.</p>
 */
class KeycloakScimProvisioningLiveTest {

    static final String SP = "scim-locataire";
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
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent : la preuve live du provisionnement SCIM est sautée");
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

    /** Le realm du locataire (une application, le courtier OIDC « entra ») et le realm qui joue Entra. */
    static void realms() {
        RealmRepresentation idp = new RealmRepresentation();
        idp.setRealm(IDP);
        idp.setEnabled(true);
        admin.realms().create(idp);
        ClientRepresentation broker = new ClientRepresentation();
        // Pas « broker » : ce client existe déjà dans tout realm, en bearer-only.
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
        // Le navigateur joint Keycloak par le port publié ; Keycloak, lui, appelle son propre port interne.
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

    /** Une personne de « l'annuaire » (le realm qui joue Entra) ; rend son identifiant, l'objectId du rôle. */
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
    @DisplayName("compte provisionné SANS mot de passe, lié à (entra, objectId) : la PREMIÈRE connexion par le courtier ouvre CE compte ; désactivé, plus de connexion")
    void theFirstSignInOpensTheProvisionedAccount() throws Exception {
        String objectId = directoryPerson("ada");
        User provisioned = adapter.createProvisionedUser(tenant, user("ada.lovelace"), true).block();
        assertThat(provisioned).isNotNull();
        String accountId = provisioned.getRemoteUserId();
        UserRepresentation account = admin.realm(SP).users().get(accountId).toRepresentation();
        assertThat(account.isEnabled()).isTrue();
        assertThat(account.isEmailVerified()).isTrue();
        assertThat(admin.realm(SP).users().get(accountId).credentials()).as("aucun mot de passe").isEmpty();

        adapter.linkFederatedIdentity(tenant, accountId, new FederatedIdentityLink(ALIAS, objectId, "ada")).block();
        assertThat(adapter.findFederatedIdentities(tenant, accountId).collectList().block())
                .containsExactly(new FederatedIdentityLink(ALIAS, objectId, "ada"));

        String code = brokerLogin("ada", IDP_USER_PASSWORD);
        assertThat(code).as("connexion par le courtier").isNotNull();
        assertThat(subjectOf(code)).as("le jeton est celui du compte PROVISIONNÉ").isEqualTo(accountId);
        assertThat(admin.realm(SP).users().search("ada", 0, 10)).as("aucun second compte créé").hasSize(1);

        // Entra envoie active: false — le compte ne s'ouvre plus. Une retouche du profil ne le réactive pas.
        adapter.setEnabled(tenant, accountId, false).block();
        provisioned.setFirstname("Augusta");
        adapter.updateUser(tenant, provisioned).block();
        UserRepresentation disabled = admin.realm(SP).users().get(accountId).toRepresentation();
        assertThat(disabled.isEnabled()).as("updateUser ne réactive pas").isFalse();
        assertThat(disabled.getFirstName()).isEqualTo("Augusta");
        assertThat(brokerLogin("ada", IDP_USER_PASSWORD)).as("compte désactivé : pas de code").isNull();

        adapter.setEnabled(tenant, accountId, true).block();
        assertThat(admin.realm(SP).users().get(accountId).toRepresentation().isEnabled()).isTrue();
    }

    @Test
    @DisplayName("une identité liée à un compte ne se lie pas à un autre (FEDERATED_IDENTITY_TAKEN) ; un nom pris : 409")
    void anIdentityIsLinkedToOneAccount() {
        String objectId = UUID.randomUUID().toString();
        String first = adapter.createProvisionedUser(tenant, user("grace"), true).block().getRemoteUserId();
        String second = adapter.createProvisionedUser(tenant, user("hopper"), true).block().getRemoteUserId();
        adapter.linkFederatedIdentity(tenant, first, new FederatedIdentityLink(ALIAS, objectId, "grace")).block();
        assertThatThrownBy(() -> adapter.linkFederatedIdentity(tenant, second, new FederatedIdentityLink(ALIAS, objectId, "grace")).block())
                .isInstanceOfSatisfying(ConflictException.class, e -> assertThat(e.getError().getCode()).isEqualTo("FEDERATED_IDENTITY_TAKEN"));
        assertThatThrownBy(() -> adapter.linkFederatedIdentity(tenant, first, new FederatedIdentityLink(ALIAS, UUID.randomUUID().toString(), "g")).block())
                .as("un compte déjà lié à ce fournisseur").isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> adapter.createProvisionedUser(tenant, user("GRACE"), true).block())
                .isInstanceOf(ConflictException.class);
    }

    @Test
    @DisplayName("adoption : un compte du realm se retrouve par son nom OU son adresse, sans casse ; rien pour un inconnu")
    void findByUsernameOrEmail() {
        String id = adapter.createProvisionedUser(tenant, user("barbara"), true).block().getRemoteUserId();
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "BARBARA", null).block().getRemoteUserId()).isEqualTo(id);
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "inconnue", "Barbara@A.test").block().getRemoteUserId()).isEqualTo(id);
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "inconnue", "inconnue@a.test").blockOptional()).isEmpty();
        // Deux comptes distincts pour le nom et pour l'adresse : aucune adoption (ce serait un pari).
        User other = user("linus");
        other.setEmail("barbara-bis@a.test");
        adapter.createProvisionedUser(tenant, other, true).block();
        assertThat(adapter.findUserByUsernameOrEmail(tenant, "linus", "barbara@a.test").blockOptional()).isEmpty();
    }

    // --- navigateur minimal ------------------------------------------------------------------------------------

    /**
     * La connexion par le courtier {@value #ALIAS} ({@code kc_idp_hint}) : le formulaire du realm qui joue Entra, puis
     * le retour vers l'application. Rend le code, ou {@code null} si le parcours finit sur une page sans formulaire
     * (compte désactivé).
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
                    // Le formulaire revient : la connexion a été refusée.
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
        throw new AssertionError("le parcours du courtier ne s'est pas terminé en 20 étapes");
    }

    /** Le {@code sub} du jeton d'accès que le code donne à l'application. */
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
