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
 * ADR 0129 (2026-12-17) : un fournisseur d'identité DÉCLARÉ, contre un VRAI Keycloak 26.7.4, par le vrai chemin de
 * l'API ({@link IdentityProviderManager} + {@link KeycloakRemoteIdentityProviderRegistryAdapter}, base en mémoire).
 * Le realm {@code platform} joue le SSO de Diametral avec un client PUBLIC {@code graal-data} (PKCE S256, comme en
 * production) ; le realm {@code locataire} a déjà un compte LOCAL de même adresse, et un fournisseur « Entra » créé à la
 * main. La déclaration donne :
 * <ul>
 *   <li>le fournisseur créé (découverte importée), le redirecteur par défaut posé, le flux d'auto-liaison créé et lié,
 *       l'Entra intact ;</li>
 *   <li>un second passage qui n'écrit RIEN — mesuré par les événements d'administration du realm ;</li>
 *   <li>un parcours de navigateur : la console part droit au SSO, la connexion revient avec un code sans AUCUNE page du
 *       realm du locataire (ni « lier le compte », ni revue de profil) et le compte EXISTANT est relié, aucun créé — le
 *       secret de convention est ignoré par le client public ;</li>
 *   <li>la déclaration passée à {@code false} : la liaison est retirée, rien n'est supprimé.</li>
 * </ul>
 * Keycloak écoute sur le MÊME port dans le conteneur et sur le poste : l'URL de découverte importée par Keycloak vaut
 * aussi pour le navigateur du test. <strong>Docker requis</strong> : sans Docker (CI Tekton), le test est SAUTÉ — les
 * tests unitaires {@code DeclaredIdentityProvidersTest}, {@code KeycloakTrustedBrokerLoginTest} et
 * {@code EmailLinkingIsOperatorOnlyTest} tiennent la même promesse sans réseau.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeclaredIdentityProvidersLiveTest {

    static final String SSO = "platform";
    static final String REALM = "locataire";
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
        Assumptions.assumeTrue(KeycloakFederationLiveTest.dockerAvailable(), "Docker absent : preuve live des fournisseurs déclarés sautée");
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

        // Le SSO de Diametral : un client PUBLIC (PKCE S256), une personne à l'adresse vérifiée.
        realm(SSO);
        ClientRepresentation broker = new ClientRepresentation();
        broker.setClientId("graal-data");
        broker.setPublicClient(true);
        broker.setStandardFlowEnabled(true);
        broker.setRedirectUris(List.of(baseUrl + "/realms/" + REALM + "/broker/*"));
        broker.setAttributes(new HashMap<>(Map.of("pkce.code.challenge.method", "S256")));
        admin.realm(SSO).clients().create(broker).close();
        admin.realm(SSO).users().create(user("jeanne.martin", true, PASSWORD)).close();

        // Le realm du locataire : la console, un compte LOCAL de même adresse (autre nom d'utilisateur), l'Entra fait main.
        realm(REALM);
        RealmResource locataire = admin.realm(REALM);
        RealmRepresentation events = locataire.toRepresentation();
        events.setAdminEventsEnabled(true);
        events.setAdminEventsDetailsEnabled(true);
        locataire.update(events);
        ClientRepresentation app = new ClientRepresentation();
        app.setClientId(APP);
        app.setPublicClient(true);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of(CALLBACK));
        locataire.clients().create(app).close();
        locataire.users().create(user("jeanne", false, UUID.randomUUID().toString())).close();
        localUserId = locataire.users().search("jeanne", true).get(0).getId();
        IdentityProviderRepresentation entra = new IdentityProviderRepresentation();
        entra.setAlias("entra");
        entra.setDisplayName("Microsoft Entra (Diametral)");
        entra.setProviderId("oidc");
        entra.setEnabled(true);
        entra.setConfig(new HashMap<>(Map.of("authorizationUrl", "https://login.microsoftonline.com/x/oauth2/v2.0/authorize",
                "tokenUrl", "https://login.microsoftonline.com/x/oauth2/v2.0/token", "clientId", "entra-app", "clientSecret", "vrai-secret",
                "clientAuthMethod", "client_secret_post")));
        locataire.identityProviders().create(entra).close();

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
        entraRow.setClientSecret("vrai-secret");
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
    @DisplayName("premier passage : fournisseur créé (découverte importée), redirecteur par défaut posé, flux d'auto-liaison créé et lié ; l'Entra intact")
    void firstPassCreatesEverything() {
        admin.realm(REALM).clearAdminEvents();
        List<String> changes = reconciler(true).reconcile().block();

        assertThat(changes).isNotEmpty();
        List<IdentityProvider> declared = store.of(tenant).values().stream().filter(p -> "SSO Diametral".equals(p.getName())).toList();
        assertThat(declared).hasSize(1);
        alias = declared.get(0).getId();
        RealmResource locataire = admin.realm(REALM);
        IdentityProviderRepresentation sso = locataire.identityProviders().get(alias).toRepresentation();
        assertThat(sso.getDisplayName()).isEqualTo("SSO Diametral");
        assertThat(sso.getProviderId()).isEqualTo("keycloak-oidc");
        assertThat(sso.getConfig()).containsEntry("clientId", "graal-data")
                .containsEntry("defaultScope", "openid email profile")
                .containsEntry("pkceEnabled", "true")
                .containsEntry("authorizationUrl", baseUrl + "/realms/" + SSO + "/protocol/openid-connect/auth");
        assertThat(sso.isTrustEmail()).isTrue();
        assertThat(sso.getFirstBrokerLoginFlowAlias()).isEqualTo(KeycloakTrustedBrokerLogin.FLOW);
        assertThat(KeycloakDefaultIdentityProvider.read(locataire)).contains(alias);

        List<AuthenticationExecutionInfoRepresentation> flow = locataire.flows().getExecutions(KeycloakTrustedBrokerLogin.FLOW);
        assertThat(flow).extracting(e -> e.getLevel() + ":" + (e.getProviderId() == null ? e.getDisplayName() : e.getProviderId()) + ":" + e.getRequirement())
                .containsExactly("0:idp-create-user-if-unique:ALTERNATIVE", "0:idp-auto-link:ALTERNATIVE");
        assertThat(locataire.identityProviders().get(alias).getMappers())
                .anyMatch(m -> KeycloakTrustedBrokerLogin.USERNAME_MAPPER.equals(m.getName()));

        IdentityProviderRepresentation entra = locataire.identityProviders().get("entra").toRepresentation();
        assertThat(entra.getFirstBrokerLoginFlowAlias()).isNotEqualTo(KeycloakTrustedBrokerLogin.FLOW);
        assertThat(entra.isTrustEmail()).isNotEqualTo(Boolean.TRUE);
        assertThat(store.of(tenant).get("entra").getClientSecret()).isEqualTo("vrai-secret");
        assertThat(locataire.getAdminEvents()).as("la mesure des écritures voit bien celles du premier passage").isNotEmpty();
    }

    @Test
    @Order(2)
    @DisplayName("second passage : aucun changement, AUCUNE écriture (événements d'administration du realm vides, base intacte)")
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
    @DisplayName("navigateur : droit au SSO, retour avec un code sans aucune page du realm, le compte EXISTANT relié, aucun créé")
    void theExistingAccountIsLinkedWithoutAnyPrompt() throws Exception {
        List<String> visited = new ArrayList<>();
        String code = login(visited);

        assertThat(code).as("parcours : %s", visited).isNotBlank();
        assertThat(visited.get(1)).as("la console part droit vers le courtier, sans formulaire du realm")
                .contains("/realms/" + REALM + "/broker/" + alias + "/login");
        List<UserRepresentation> withTheAddress = admin.realm(REALM).users().searchByEmail(EMAIL, true);
        assertThat(withTheAddress).extracting(UserRepresentation::getId).containsExactly(localUserId);
        assertThat(admin.realm(REALM).users().get(localUserId).getFederatedIdentity())
                .anyMatch(link -> alias.equals(link.getIdentityProvider()));
    }

    @Test
    @Order(4)
    @DisplayName("déclaration passée à false : la liaison est retirée (flux par défaut, trustEmail faux) ; rien n'est supprimé")
    void unlinkingRevokesAndDeletesNothing() {
        List<String> changes = reconciler(false).reconcile().block();

        assertThat(changes).anyMatch(c -> c.contains("RETIRÉE"));
        RealmResource locataire = admin.realm(REALM);
        IdentityProviderRepresentation sso = locataire.identityProviders().get(alias).toRepresentation();
        assertThat(sso.isTrustEmail()).isFalse();
        assertThat(sso.getFirstBrokerLoginFlowAlias()).isEqualTo("first broker login");
        assertThat(locataire.identityProviders().findAll()).extracting(IdentityProviderRepresentation::getAlias).contains(alias, "entra");
        assertThat(locataire.flows().getFlows()).anyMatch(f -> KeycloakTrustedBrokerLogin.FLOW.equals(f.getAlias()));
        assertThat(store.of(tenant)).containsKeys(alias, "entra");
        assertThat(store.deletes).isZero();
    }

    /**
     * Une demande d'autorisation de la console au realm du locataire, menée jusqu'au code. Seul le SSO peut afficher une
     * page (son formulaire) : une page 200 du realm du locataire (« lier le compte », revue de profil) fait échouer.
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
            assertThat(response.statusCode()).as("étape %d (%s) : %s", step, next, response.body()).isEqualTo(200);
            assertThat(next.getPath()).as("page inattendue du realm du locataire à l'étape %d : %s", step, response.body())
                    .startsWith("/realms/" + SSO + "/");
            Matcher form = KeycloakMfaPolicyLiveTest.FORM.matcher(response.body());
            assertThat(form.find()).as("formulaire du SSO à l'étape %d : %s", step, response.body()).isTrue();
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
        throw new AssertionError("parcours non terminé en 20 étapes : " + visited);
    }
}
