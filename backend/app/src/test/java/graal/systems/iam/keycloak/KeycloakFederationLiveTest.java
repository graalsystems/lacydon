package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.admin.client.Keycloak;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.FederatedIdentityRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.KeysMetadataRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F8.8 (2026-10-10) : la federation d'identite de graal contre de VRAIS serveurs — Keycloak 26.7.4 (le
 * meme que la plateforme) et un OpenLDAP en conteneur ({@code src/test/resources/federation/openldap}).
 * L'adaptateur de graal ({@link KeycloakRemoteIdentityProviderRegistryAdapter}, celui que
 * {@code POST /identity-providers} appelle) cree les fournisseurs dans le realm du locataire ; le test
 * prouve ensuite qu'un utilisateur SE CONNECTE par eux :
 * <ul>
 *   <li>LDAP : connexion test refusee pour un mauvais mot de passe de liaison (rien n'est cree) ; puis
 *       federation creee, et un compte de l'annuaire obtient un jeton du realm du locataire avec son mot
 *       de passe LDAP (le compte est importe, en lecture seule) ; retiree, il ne se connecte plus ;</li>
 *   <li>SAML : un second realm joue l'IdP SAML de test ; graal cree le courtier SAML (URL SSO, entite
 *       et certificat de signature) ; un parcours de navigateur complet — redirection, formulaire de
 *       l'IdP, reponse SAML signee POSTee au courtier — se termine par un code puis un jeton du realm du
 *       locataire, et le compte porte le lien federe vers ce fournisseur ;</li>
 *   <li>import du descripteur SAML par {@code metadata.metadata_url}.</li>
 * </ul>
 * Mots de passe tires au hasard a chaque execution, jamais ecrits. <strong>Docker requis</strong> : sans
 * Docker (CI Tekton, qui n'a qu'un PostgreSQL), le test est SAUTE, pas vert.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KeycloakFederationLiveTest {

    static final String KEYCLOAK_IMAGE = "quay.io/keycloak/keycloak:26.7.4";
    static final String LDAP_IMAGE = "graal-test/openldap:alpine3.21";
    static final String SP = "fed-locataire";
    static final String IDP = "fed-idp-saml";
    static final String APP = "fed-app";
    static final String CALLBACK = "http://localhost/fed-callback";

    static final String KC_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String LDAP_ADMIN_PASSWORD = UUID.randomUUID().toString();
    static final String LDAP_USER_PASSWORD = UUID.randomUUID().toString();
    static final String SAML_USER_PASSWORD = UUID.randomUUID().toString();
    static final String APP_SECRET = UUID.randomUUID().toString();

    static Network network;
    static GenericContainer<?> ldap;
    static GenericContainer<?> keycloak;
    static Keycloak admin;
    static KeycloakRemoteIdentityProviderRegistryAdapter adapter;
    static String baseUrl;
    static Tenant tenant;

    @BeforeAll
    static void start() {
        Assumptions.assumeTrue(dockerAvailable(), "Docker absent : la preuve live de la federation est sautee");
        network = Network.newNetwork();
        ldap = new GenericContainer<>(ldapImage())
                .withNetwork(network).withNetworkAliases("annuaire")
                .withEnv("LDAP_ADMIN_PASSWORD", LDAP_ADMIN_PASSWORD)
                .withEnv("LDAP_USER_PASSWORD", LDAP_USER_PASSWORD)
                .withExposedPorts(389)
                .waitingFor(Wait.forLogMessage(".*slapd starting.*\\n", 1).withStartupTimeout(Duration.ofSeconds(60)));
        ldap.start();
        keycloak = new GenericContainer<>(KEYCLOAK_IMAGE)
                .withNetwork(network).withNetworkAliases("keycloak")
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
        tenant.setId("t-federation");
        tenant.setName("federation");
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
        if (ldap != null) {
            ldap.stop();
        }
        if (network != null) {
            network.close();
        }
    }

    static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** L'image du poste si elle existe, sinon construite depuis le Dockerfile versionne. */
    static java.util.concurrent.Future<String> ldapImage() {
        // Inspection directe, pas `listImagesCmd().withImageNameFilter` : ce filtre passe par l'ancien paramètre
        // `filter`, ignoré par les moteurs récents (Docker Desktop 27.5, mesuré le 2026-10-21) — la liste rendait
        // toutes les images, l'image absente passait pour présente et Testcontainers tentait de la tirer d'un registre.
        boolean present;
        try {
            DockerClientFactory.instance().client().inspectImageCmd(LDAP_IMAGE).exec();
            present = true;
        } catch (com.github.dockerjava.api.exception.NotFoundException absent) {
            present = false;
        }
        if (present) {
            return java.util.concurrent.CompletableFuture.completedFuture(LDAP_IMAGE);
        }
        return new ImageFromDockerfile(LDAP_IMAGE, false)
                .withFileFromPath(".", Path.of("src/test/resources/federation/openldap"));
    }

    /** Le realm du locataire (avec une application cliente) et le realm qui joue l'IdP SAML. */
    static void realms() {
        RealmRepresentation sp = new RealmRepresentation();
        sp.setRealm(SP);
        sp.setEnabled(true);
        admin.realms().create(sp);
        ClientRepresentation app = new ClientRepresentation();
        app.setClientId(APP);
        app.setSecret(APP_SECRET);
        app.setPublicClient(false);
        app.setDirectAccessGrantsEnabled(true);
        app.setStandardFlowEnabled(true);
        app.setRedirectUris(List.of(CALLBACK));
        admin.realm(SP).clients().create(app).close();

        RealmRepresentation idp = new RealmRepresentation();
        idp.setRealm(IDP);
        idp.setEnabled(true);
        admin.realms().create(idp);
        UserRepresentation bob = new UserRepresentation();
        bob.setUsername("bob");
        bob.setEmail("bob@idp.graal.test");
        bob.setFirstName("Bob");
        bob.setLastName("Saml");
        bob.setEnabled(true);
        bob.setEmailVerified(true);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(SAML_USER_PASSWORD);
        password.setTemporary(false);
        bob.setCredentials(List.of(password));
        admin.realm(IDP).users().create(bob).close();
        // Le client SAML de l'IdP = le fournisseur de services, identifie par l'entite du realm du locataire.
        ClientRepresentation samlClient = new ClientRepresentation();
        samlClient.setClientId(baseUrl + "/realms/" + SP);
        samlClient.setProtocol("saml");
        samlClient.setEnabled(true);
        samlClient.setRedirectUris(List.of(baseUrl + "/realms/" + SP + "/broker/*"));
        samlClient.setAttributes(Map.of(
                "saml.client.signature", "false",
                "saml.server.signature", "true",
                "saml.assertion.signature", "true",
                "saml.authnstatement", "true",
                "saml_name_id_format", "username",
                "saml_force_name_id_format", "true"));
        admin.realm(IDP).clients().create(samlClient).close();
    }

    static IdentityProvider provider(String type, String name, Map<String, Object> config, String clientId, String clientSecret) {
        IdentityProvider provider = new IdentityProvider();
        provider.setId(UUID.randomUUID().toString());
        provider.setTenantId(tenant.getId());
        provider.setType(type);
        provider.setName(name);
        provider.setClientId(clientId);
        provider.setClientSecret(clientSecret);
        Metadata metadata = new Metadata();
        config.forEach(metadata::set);
        provider.setMetadata(metadata);
        return provider;
    }

    static IdentityProvider ldapProvider(String bindPassword) {
        return provider("ldap", "Annuaire de test", Map.of(
                        "connection_url", "ldap://annuaire:389",
                        "users_dn", "ou=people,dc=graal,dc=test"),
                "cn=admin,dc=graal,dc=test", bindPassword);
    }

    /** Le statut d'un grant password ; un refus porte {@code invalid_grant} (le corps est verifie). */
    static int passwordGrant(String username, String password) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("grant_type", "password", "client_id", APP,
                        "client_secret", APP_SECRET, "username", username, "password", password, "scope", "openid"))))
                .build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            // Keycloak refuse un mot de passe faux ou un compte inconnu en 400 ou 401 selon la version :
            // c'est invalid_grant qui fait foi, pas le code.
            assertThat(response.body()).as("refus de %s", username).contains("invalid_grant");
            return 401;
        }
        return 200;
    }

    @Test
    @Order(1)
    @DisplayName("LDAP : un mot de passe de liaison refuse par l'annuaire → 400 IDENTITY_PROVIDER_INVALID, aucun composant cree")
    void aWrongBindIsRefusedBeforeCreation() {
        IdentityProvider wrong = ldapProvider("pas-le-bon-" + UUID.randomUUID());
        assertThatThrownBy(() -> adapter.createIdentityProvider(tenant, wrong).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("IDENTITY_PROVIDER_INVALID"));
        RealmResource realm = admin.realm(SP);
        assertThat(realm.components().query(realm.toRepresentation().getId(), KeycloakFederation.USER_STORAGE, wrong.getId())).isEmpty();
    }

    @Test
    @Order(2)
    @DisplayName("LDAP : federation creee par graal ; un compte de l'annuaire se connecte au realm du locataire, en lecture seule ; retiree, il ne se connecte plus")
    void anLdapUserLogsIn() throws Exception {
        assertThat(passwordGrant("lucie", LDAP_USER_PASSWORD)).as("avant la federation").isEqualTo(401);

        IdentityProvider directory = ldapProvider(LDAP_ADMIN_PASSWORD);
        adapter.createIdentityProvider(tenant, directory).block();

        assertThat(passwordGrant("lucie", LDAP_USER_PASSWORD)).as("mot de passe LDAP").isEqualTo(200);
        assertThat(passwordGrant("lucie", "faux-" + UUID.randomUUID())).as("mauvais mot de passe").isEqualTo(401);
        List<UserRepresentation> imported = admin.realm(SP).users().search("lucie", true);
        assertThat(imported).singleElement().satisfies(user -> {
            assertThat(user.getEmail()).isEqualTo("lucie@annuaire.graal.test");
            assertThat(user.getFederationLink()).as("lie a la federation").isNotBlank();
        });
        RealmResource realm = admin.realm(SP);
        String realmId = realm.toRepresentation().getId();
        assertThat(realm.components().query(realmId, KeycloakFederation.USER_STORAGE, directory.getId()))
                .singleElement().satisfies(c -> assertThat(c.getConfig().getFirst("editMode")).isEqualTo("READ_ONLY"));

        // Renommer passe par graal (mise a jour du composant), le mot de passe de liaison reste valable.
        directory.setName("Annuaire renomme");
        adapter.updateIdentityProvider(tenant, directory).block();
        assertThat(passwordGrant("marc", LDAP_USER_PASSWORD)).isEqualTo(200);

        adapter.deleteIdentityProvider(tenant, directory).block();
        assertThat(realm.components().query(realmId, KeycloakFederation.USER_STORAGE, directory.getId())).isEmpty();
        assertThat(passwordGrant("lucie", LDAP_USER_PASSWORD)).as("federation retiree").isEqualTo(401);
    }

    @Test
    @Order(3)
    @DisplayName("SAML : courtier cree par graal ; parcours navigateur complet → code, jeton du realm du locataire, compte lie au fournisseur")
    void aSamlUserLogsInThroughTheBroker() throws Exception {
        String certificate = signingCertificate(IDP);
        IdentityProvider saml = provider("saml", "IdP SAML de test", Map.of(
                "sso_url", baseUrl + "/realms/" + IDP + "/protocol/saml",
                "entity_id", baseUrl + "/realms/" + IDP,
                "signing_certificate", certificate,
                "name_id_format", "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified"), null, null);
        adapter.createIdentityProvider(tenant, saml).block();
        IdentityProviderRepresentation created = admin.realm(SP).identityProviders().get(saml.getId()).toRepresentation();
        assertThat(created.getProviderId()).isEqualTo("saml");
        assertThat(created.getConfig()).containsEntry("validateSignature", "true").containsEntry("wantAssertionsSigned", "true");

        String code = samlBrowserLogin(saml.getId(), "bob", SAML_USER_PASSWORD);
        HttpResponse<String> token = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("grant_type", "authorization_code", "client_id", APP,
                        "client_secret", APP_SECRET, "code", code, "redirect_uri", CALLBACK))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(token.statusCode()).as("echange du code : %s", token.body()).isEqualTo(200);
        assertThat(token.body()).contains("\"access_token\"");

        UserRepresentation bob = admin.realm(SP).users().search("bob", true).stream().findFirst().orElseThrow();
        List<FederatedIdentityRepresentation> links = admin.realm(SP).users().get(bob.getId()).getFederatedIdentity();
        assertThat(links).singleElement().satisfies(link -> {
            assertThat(link.getIdentityProvider()).isEqualTo(saml.getId());
            assertThat(link.getUserName()).isEqualTo("bob");
        });
    }

    @Test
    @Order(4)
    @DisplayName("SAML : metadata.metadata_url — Keycloak importe le descripteur de l'IdP (URL SSO, certificat)")
    void theSamlDescriptorIsImported() {
        IdentityProvider saml = provider("saml", "IdP SAML par descripteur", Map.of(
                // Joint par Keycloak lui-meme, dans son conteneur.
                "metadata_url", "http://localhost:8080/realms/" + IDP + "/protocol/saml/descriptor"), null, null);
        adapter.createIdentityProvider(tenant, saml).block();
        Map<String, String> config = admin.realm(SP).identityProviders().get(saml.getId()).toRepresentation().getConfig();
        assertThat(config.get("singleSignOnServiceUrl")).endsWith("/realms/" + IDP + "/protocol/saml");
        assertThat(config.get("signingCertificate")).isNotBlank();
        assertThat(config).containsEntry("validateSignature", "true");

        // Un descripteur injoignable : 400 nomme, rien de cree.
        IdentityProvider unreachable = provider("saml", "IdP absent", Map.of(
                "metadata_url", "http://idp-absent.invalid/descriptor"), null, null);
        assertThatThrownBy(() -> adapter.createIdentityProvider(tenant, unreachable).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("IDENTITY_PROVIDER_INVALID"));
        assertThat(admin.realm(SP).identityProviders().findAll()).noneMatch(p -> p.getAlias().equals(unreachable.getId()));
    }

    @Test
    @Order(5)
    @DisplayName("F9.11 : le theme de connexion choisi par le locataire est pose sur SON realm (loginTheme, emailTheme), le reste intact")
    void theLoginThemeReachesTheRealm() {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("keycloak", admin);
        graal.systems.system.keycloak.KeycloakRealmThemeAdapter themes =
                new graal.systems.system.keycloak.KeycloakRealmThemeAdapter(beans.getBeanProvider(Keycloak.class));
        themes.applyLoginTheme(tenant, "keycloak.v2").block();
        RealmRepresentation realm = admin.realm(SP).toRepresentation();
        assertThat(realm.getLoginTheme()).isEqualTo("keycloak.v2");
        assertThat(realm.getEmailTheme()).isEqualTo("keycloak.v2");
        assertThat(realm.isEnabled()).isTrue();
        assertThat(admin.realm(SP).clients().findByClientId(APP)).as("le realm n'est pas reecrit").hasSize(1);
    }

    @Test
    @Order(6)
    @DisplayName("F9.11 : le domaine personnalise est admis en redirection par le client du realm ; l'ancien ne l'est plus")
    void theCustomDomainIsAnAcceptedRedirect() throws Exception {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("keycloak", admin);
        graal.systems.system.keycloak.KeycloakRealmThemeAdapter themes =
                new graal.systems.system.keycloak.KeycloakRealmThemeAdapter(beans.getBeanProvider(Keycloak.class), APP);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        assertThat(authorize(http, "https://console.fed.example/callback")).as("avant : domaine inconnu").isEqualTo(400);

        themes.applyCustomDomain(tenant, null, "console.fed.example").block();
        assertThat(authorize(http, "https://console.fed.example/callback")).as("domaine declare : page de connexion").isEqualTo(200);
        assertThat(authorize(http, CALLBACK)).as("les redirections existantes restent").isEqualTo(200);
        ClientRepresentation client = admin.realm(SP).clients().findByClientId(APP).getFirst();
        assertThat(client.getWebOrigins()).contains("https://console.fed.example");

        themes.applyCustomDomain(tenant, "console.fed.example", "data.fed.example").block();
        assertThat(authorize(http, "https://console.fed.example/callback")).as("ancien domaine retire").isEqualTo(400);
        assertThat(authorize(http, "https://data.fed.example/")).isEqualTo(200);

        themes.applyCustomDomain(tenant, "data.fed.example", null).block();
        assertThat(authorize(http, "https://data.fed.example/")).as("domaine supprime").isEqualTo(400);
        assertThat(admin.realm(SP).clients().findByClientId(APP).getFirst().getRedirectUris()).containsExactly(CALLBACK);
    }

    @Test
    @Order(7)
    @DisplayName("seconde revue de DK1 : au premier passage par un fournisseur d'identite, la personne ne choisit pas son nom (il devient celui de son principal Kerberos) ; sans le correctif, elle le choisissait")
    void theUsernameIsNotChosenAtTheFirstBrokerLogin() throws Exception {
        String certificate = signingCertificate(IDP);
        IdentityProvider saml = provider("saml", "IdP SAML du premier courtage", Map.of(
                "sso_url", baseUrl + "/realms/" + IDP + "/protocol/saml",
                "entity_id", baseUrl + "/realms/" + IDP,
                "signing_certificate", certificate,
                "name_id_format", "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified"), null, null);
        adapter.createIdentityProvider(tenant, saml).block();
        String carolPassword = UUID.randomUUID().toString();
        String davePassword = UUID.randomUUID().toString();
        // Sans adresse : Keycloak montre le formulaire « Review Profile » (mode « missing » du flux first broker login).
        idpUser("carol", carolPassword);
        idpUser("dave", davePassword);

        // Le realm tel que Keycloak le cree (avant le correctif) : le nom est EDITABLE au premier courtage.
        samlBrowserLogin(saml.getId(), "carol", carolPassword, "usurpe-carol");
        // Renommer par l'API d'administration etait DEJA refuse (editUsernameAllowed faux) : le correctif n'y change rien.
        UserRepresentation carol = admin.realm(SP).users().search("usurpe-carol", true).getFirst();
        carol.setUsername("carol.renamed");
        assertThatThrownBy(() -> admin.realm(SP).users().get(carol.getId()).update(carol))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class);

        assertThat(graal.systems.tenant.identity.keycloak.UsernameNotEditable.ensure(admin.realm(SP))).isNotEmpty();
        assertThat(graal.systems.tenant.identity.keycloak.UsernameNotEditable.ensure(admin.realm(SP))).as("idempotent").isEmpty();
        assertThat(admin.realm(SP).users().userProfile().getConfiguration().getAttribute("username").getPermissions().getEdit())
                .containsExactly("admin");

        samlBrowserLogin(saml.getId(), "dave", davePassword, "usurpe-dave");
        assertThat(admin.realm(SP).users().search("usurpe-dave", true)).as("le nom choisi n'est pas pris").isEmpty();
        UserRepresentation dave = admin.realm(SP).users().search("dave", true).stream().findFirst().orElseThrow();
        assertThat(admin.realm(SP).users().get(dave.getId()).getFederatedIdentity())
                .singleElement().satisfies(link -> assertThat(link.getIdentityProvider()).isEqualTo(saml.getId()));
        // L'administration (graal-api, SCIM) nomme toujours un compte qu'elle CREE ; renommer reste refuse, comme avant.
        UserRepresentation created = new UserRepresentation();
        created.setUsername("erin.admin");
        created.setEmail("erin@idp.graal.test");
        created.setFirstName("Erin");
        created.setLastName("Admin");
        created.setEnabled(true);
        try (jakarta.ws.rs.core.Response response = admin.realm(SP).users().create(created)) {
            assertThat(response.getStatus()).isEqualTo(201);
        }
        assertThat(admin.realm(SP).users().search("erin.admin", true)).hasSize(1);
        dave.setUsername("dave.renamed");
        assertThatThrownBy(() -> admin.realm(SP).users().get(dave.getId()).update(dave))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class);
    }

    static void idpUser(String username, String secret) {
        UserRepresentation user = new UserRepresentation();
        user.setUsername(username);
        user.setFirstName(username);
        user.setLastName("Saml");
        user.setEnabled(true);
        CredentialRepresentation password = new CredentialRepresentation();
        password.setType(CredentialRepresentation.PASSWORD);
        password.setValue(secret);
        password.setTemporary(false);
        user.setCredentials(List.of(password));
        admin.realm(IDP).users().create(user).close();
    }

    /** Statut de la demande d'autorisation OIDC du client {@link #APP} pour cette redirection (200 = formulaire, 400 = refusee). */
    static int authorize(HttpClient http, String redirectUri) throws Exception {
        URI uri = URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/auth?" + form(Map.of(
                "client_id", APP, "redirect_uri", redirectUri, "response_type", "code", "scope", "openid")));
        return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    // --- outillage -----------------------------------------------------------------------------

    static String signingCertificate(String realm) {
        KeysMetadataRepresentation keys = admin.realm(realm).keys().getKeyMetadata();
        return keys.getKeys().stream()
                .filter(k -> "RS256".equals(k.getAlgorithm()) && k.getCertificate() != null)
                .findFirst().orElseThrow().getCertificate();
    }

    static final Pattern FORM = Pattern.compile("<form[^>]*action=\"([^\"]+)\"[^>]*>(.*?)</form>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    static final Pattern INPUT = Pattern.compile("<input[^>]*>", Pattern.CASE_INSENSITIVE);
    static final Pattern ATTRIBUTE = Pattern.compile("(name|value)=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);

    /**
     * Un navigateur minimal : suit les redirections a la main, soumet les formulaires auto-postes (requete
     * et reponse SAML), remplit le formulaire de connexion de l'IdP et celui du premier courtage, jusqu'a la
     * redirection vers l'application qui porte le code.
     */
    static String samlBrowserLogin(String alias, String username, String password) throws Exception {
        return samlBrowserLogin(alias, username, password, null);
    }

    /**
     * Comme ci-dessus ; {@code chosenUsername} non nul : la personne remplace le nom propose au formulaire du premier
     * courtage (une fois ; un formulaire rendu de nouveau garde ce que Keycloak y met).
     */
    static String samlBrowserLogin(String alias, String username, String password, String chosenUsername) throws Exception {
        boolean chosen = false;
        // Un pot de cookies MANUEL : Keycloak pose ses cookies de session en SameSite=None; Secure, que le
        // CookieManager du JDK ne renvoie jamais sur http:// (un navigateur, si, sur localhost).
        Map<String, String> jar = new LinkedHashMap<>();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        URI next = URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/auth?" + form(Map.of(
                "client_id", APP, "redirect_uri", CALLBACK, "response_type", "code", "scope", "openid", "kc_idp_hint", alias)));
        HttpResponse<String> response = send(http, jar, HttpRequest.newBuilder(next).GET());
        for (int step = 0; step < 20; step++) {
            String location = response.headers().firstValue("Location").orElse(null);
            if (response.statusCode() / 100 == 3 && location != null) {
                URI target = next.resolve(location);
                if (target.toString().startsWith(CALLBACK)) {
                    Map<String, String> query = query(target.getRawQuery());
                    assertThat(query).as("redirection finale %s", target).containsKey("code");
                    return query.get("code");
                }
                next = target;
                response = send(http, jar, HttpRequest.newBuilder(next).GET());
                continue;
            }
            assertThat(response.statusCode()).as("etape %d sur %s : %s", step, next, response.body()).isEqualTo(200);
            Matcher form = FORM.matcher(response.body());
            assertThat(form.find()).as("un formulaire a l'etape %d (%s) : %s", step, next, response.body()).isTrue();
            URI action = next.resolve(unescape(form.group(1)));
            Map<String, String> fields = new LinkedHashMap<>();
            Matcher input = INPUT.matcher(form.group(2));
            while (input.find()) {
                Map<String, String> attributes = new LinkedHashMap<>();
                Matcher attribute = ATTRIBUTE.matcher(input.group());
                while (attribute.find()) {
                    attributes.put(attribute.group(1).toLowerCase(), unescape(attribute.group(2)));
                }
                if (attributes.containsKey("name")) {
                    fields.put(attributes.get("name"), attributes.getOrDefault("value", ""));
                }
            }
            if (fields.containsKey("password")) {
                fields.put("username", username);
                fields.put("password", password);
            } else if (chosenUsername != null && !chosen && action.getPath().startsWith("/realms/" + SP + "/login-actions/first-broker-login")) {
                // Le formulaire du premier courtage (Review Profile) : la personne y pose le nom de son choix. Une fois
                // le correctif pose, le champ n'est plus rendu ; on l'envoie quand meme (Keycloak rend le formulaire de
                // nouveau, error-user-attribute-read-only, puis le courtage se fait sous le nom donne par l'IdP).
                fields.put("username", chosenUsername);
                chosen = true;
            }
            // Formulaire du premier courtage (revue du profil) : on garde ce que l'IdP a donne, on complete.
            fields.computeIfPresent("email", (k, v) -> v.isBlank() ? username + "@idp.graal.test" : v);
            fields.computeIfPresent("firstName", (k, v) -> v.isBlank() ? "Bob" : v);
            fields.computeIfPresent("lastName", (k, v) -> v.isBlank() ? "Saml" : v);
            next = action;
            response = send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
        }
        throw new AssertionError("le parcours SAML ne s'est pas termine en 20 etapes");
    }

    /**
     * Le pot est indexe par CHEMIN puis nom : le realm du locataire et celui de l'IdP SAML vivent sur le
     * meme hote et posent les memes noms de cookies (AUTH_SESSION_ID, KC_RESTART) sous des chemins
     * differents (/realms/<realm>/) — un pot par nom seul ecrasait la session de l'un par celle de l'autre.
     */
    static HttpResponse<String> send(HttpClient http, Map<String, String> jar, HttpRequest.Builder request) throws Exception {
        HttpRequest built = request.build();
        String path = built.uri().getPath() == null || built.uri().getPath().isEmpty() ? "/" : built.uri().getPath();
        Map<String, String> sent = new LinkedHashMap<>();
        jar.entrySet().stream()
                .filter(e -> path.startsWith(e.getKey().substring(0, e.getKey().indexOf('|'))))
                // le chemin le plus long d'abord : il gagne a nom egal
                .sorted((a, b) -> Integer.compare(b.getKey().indexOf('|'), a.getKey().indexOf('|')))
                .forEach(e -> sent.putIfAbsent(e.getKey().substring(e.getKey().indexOf('|') + 1), e.getValue()));
        HttpRequest.Builder copy = HttpRequest.newBuilder(built, (name, value) -> true);
        if (!sent.isEmpty()) {
            copy.header("Cookie", sent.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; ")));
        }
        HttpResponse<String> response = http.send(copy.build(), HttpResponse.BodyHandlers.ofString());
        for (String cookie : response.headers().allValues("Set-Cookie")) {
            String[] parts = cookie.split(";");
            String pair = parts[0];
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String cookiePath = "/";
            for (String attribute : parts) {
                String a = attribute.trim();
                if (a.toLowerCase().startsWith("path=")) {
                    cookiePath = a.substring(5);
                }
            }
            String key = cookiePath + "|" + pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if (value.isEmpty() || cookie.toLowerCase().contains("max-age=0")) {
                jar.remove(key);
            } else {
                jar.put(key, value);
            }
        }
        return response;
    }

    static String unescape(String html) {
        return html.replace("&amp;", "&").replace("&quot;", "\"").replace("&#x2F;", "/").replace("&#x3D;", "=")
                .replace("&#43;", "+").replace("&#61;", "=").replace("&#x2B;", "+").replace("&lt;", "<").replace("&gt;", ">");
    }

    static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    static Map<String, String> query(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            out.put(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8),
                    eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }
}
