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
 * F8.8 (2026-10-10): graal's identity federation against REAL servers — Keycloak 26.7.4 (the same as
 * the platform's) and an OpenLDAP in a container ({@code src/test/resources/federation/openldap}).
 * graal's adapter ({@link KeycloakRemoteIdentityProviderRegistryAdapter}, the one that
 * {@code POST /identity-providers} calls) creates the providers in the tenant's realm; the test then
 * proves that a user SIGNS IN through them:
 * <ul>
 *   <li>LDAP: test connection refused for a wrong bind password (nothing is created); then
 *       federation created, and an account of the directory obtains a token of the tenant's realm with its
 *       LDAP password (the account is imported, read-only); once removed, it no longer signs in;</li>
 *   <li>SAML: a second realm plays the test SAML IdP; graal creates the SAML broker (SSO URL, entity
 *       and signing certificate); a full browser journey — redirect, the IdP's form, signed SAML
 *       response POSTed to the broker — ends with a code then a token of the tenant's realm,
 *       and the account carries the federated link to this provider;</li>
 *   <li>import of the SAML descriptor through {@code metadata.metadata_url}.</li>
 * </ul>
 * Passwords drawn at random on each run, never written. <strong>Docker required</strong>: without
 * Docker (Tekton CI, which only has a PostgreSQL), the test is SKIPPED, not green.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KeycloakFederationLiveTest {

    static final String KEYCLOAK_IMAGE = "quay.io/keycloak/keycloak:26.7.4";
    static final String LDAP_IMAGE = "graal-test/openldap:alpine3.21-2";
    static final String SP = "fed-tenant";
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
        Assumptions.assumeTrue(dockerAvailable(), "Docker absent: the live proof of the federation is skipped");
        network = Network.newNetwork();
        ldap = new GenericContainer<>(ldapImage())
                .withNetwork(network).withNetworkAliases("directory")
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

    /** The workstation's image if it exists, otherwise built from the versioned Dockerfile.
     *  Bump the tag suffix when the seed or the Dockerfile changes: an existing image is reused as is. */
    static java.util.concurrent.Future<String> ldapImage() {
        // Direct inspection, not `listImagesCmd().withImageNameFilter`: that filter goes through the old `filter`
        // parameter, ignored by recent engines (Docker Desktop 27.5, measured on 2026-10-21) — the list returned
        // all images, the absent image passed for present and Testcontainers tried to pull it from a registry.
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

    /** The tenant's realm (with a client application) and the realm that plays the SAML IdP. */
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
        // The IdP's SAML client = the service provider, identified by the entity of the tenant's realm.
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
        return provider("ldap", "Test directory", Map.of(
                        "connection_url", "ldap://directory:389",
                        "users_dn", "ou=people,dc=graal,dc=test"),
                "cn=admin,dc=graal,dc=test", bindPassword);
    }

    /** The status of a password grant; a refusal carries {@code invalid_grant} (the body is checked). */
    static int passwordGrant(String username, String password) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("grant_type", "password", "client_id", APP,
                        "client_secret", APP_SECRET, "username", username, "password", password, "scope", "openid"))))
                .build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            // Keycloak refuses a wrong password or an unknown account with 400 or 401 depending on the version:
            // invalid_grant is what counts, not the code.
            assertThat(response.body()).as("refusal of %s", username).contains("invalid_grant");
            return 401;
        }
        return 200;
    }

    @Test
    @Order(1)
    @DisplayName("LDAP: a bind password refused by the directory → 400 IDENTITY_PROVIDER_INVALID, no component created")
    void aWrongBindIsRefusedBeforeCreation() {
        IdentityProvider wrong = ldapProvider("not-the-right-one-" + UUID.randomUUID());
        assertThatThrownBy(() -> adapter.createIdentityProvider(tenant, wrong).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("IDENTITY_PROVIDER_INVALID"));
        RealmResource realm = admin.realm(SP);
        assertThat(realm.components().query(realm.toRepresentation().getId(), KeycloakFederation.USER_STORAGE, wrong.getId())).isEmpty();
    }

    @Test
    @Order(2)
    @DisplayName("LDAP: federation created by graal; a directory account signs in to the tenant's realm, read-only; once removed, it no longer signs in")
    void anLdapUserLogsIn() throws Exception {
        assertThat(passwordGrant("lucie", LDAP_USER_PASSWORD)).as("before the federation").isEqualTo(401);

        IdentityProvider directory = ldapProvider(LDAP_ADMIN_PASSWORD);
        adapter.createIdentityProvider(tenant, directory).block();

        assertThat(passwordGrant("lucie", LDAP_USER_PASSWORD)).as("LDAP password").isEqualTo(200);
        assertThat(passwordGrant("lucie", "faux-" + UUID.randomUUID())).as("wrong password").isEqualTo(401);
        List<UserRepresentation> imported = admin.realm(SP).users().search("lucie", true);
        assertThat(imported).singleElement().satisfies(user -> {
            assertThat(user.getEmail()).isEqualTo("lucie@directory.graal.test");
            assertThat(user.getFederationLink()).as("linked to the federation").isNotBlank();
        });
        RealmResource realm = admin.realm(SP);
        String realmId = realm.toRepresentation().getId();
        assertThat(realm.components().query(realmId, KeycloakFederation.USER_STORAGE, directory.getId()))
                .singleElement().satisfies(c -> assertThat(c.getConfig().getFirst("editMode")).isEqualTo("READ_ONLY"));

        // Renaming goes through graal (component update), the bind password stays valid.
        directory.setName("Renamed directory");
        adapter.updateIdentityProvider(tenant, directory).block();
        assertThat(passwordGrant("marc", LDAP_USER_PASSWORD)).isEqualTo(200);

        adapter.deleteIdentityProvider(tenant, directory).block();
        assertThat(realm.components().query(realmId, KeycloakFederation.USER_STORAGE, directory.getId())).isEmpty();
        assertThat(passwordGrant("lucie", LDAP_USER_PASSWORD)).as("federation retiree").isEqualTo(401);
    }

    @Test
    @Order(3)
    @DisplayName("SAML: broker created by graal; full browser journey → code, token of the tenant's realm, account linked to the provider")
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
        assertThat(token.statusCode()).as("code exchange: %s", token.body()).isEqualTo(200);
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
    @DisplayName("SAML: metadata.metadata_url — Keycloak imports the IdP descriptor (SSO URL, certificate)")
    void theSamlDescriptorIsImported() {
        IdentityProvider saml = provider("saml", "SAML IdP by descriptor", Map.of(
                // Reached by Keycloak itself, in its container.
                "metadata_url", "http://localhost:8080/realms/" + IDP + "/protocol/saml/descriptor"), null, null);
        adapter.createIdentityProvider(tenant, saml).block();
        Map<String, String> config = admin.realm(SP).identityProviders().get(saml.getId()).toRepresentation().getConfig();
        assertThat(config.get("singleSignOnServiceUrl")).endsWith("/realms/" + IDP + "/protocol/saml");
        assertThat(config.get("signingCertificate")).isNotBlank();
        assertThat(config).containsEntry("validateSignature", "true");

        // An unreachable descriptor: explicit 400, nothing created.
        IdentityProvider unreachable = provider("saml", "IdP absent", Map.of(
                "metadata_url", "http://idp-absent.invalid/descriptor"), null, null);
        assertThatThrownBy(() -> adapter.createIdentityProvider(tenant, unreachable).block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("IDENTITY_PROVIDER_INVALID"));
        assertThat(admin.realm(SP).identityProviders().findAll()).noneMatch(p -> p.getAlias().equals(unreachable.getId()));
    }

    @Test
    @Order(5)
    @DisplayName("F9.11: the login theme chosen by the tenant is set on ITS realm (loginTheme, emailTheme), the rest intact")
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
        assertThat(admin.realm(SP).clients().findByClientId(APP)).as("the realm is not rewritten").hasSize(1);
    }

    @Test
    @Order(6)
    @DisplayName("F9.11: the custom domain is admitted as a redirect by the realm client; the old one no longer is")
    void theCustomDomainIsAnAcceptedRedirect() throws Exception {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("keycloak", admin);
        graal.systems.system.keycloak.KeycloakRealmThemeAdapter themes =
                new graal.systems.system.keycloak.KeycloakRealmThemeAdapter(beans.getBeanProvider(Keycloak.class), APP);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        assertThat(authorize(http, "https://console.fed.example/callback")).as("before: unknown domain").isEqualTo(400);

        themes.applyCustomDomain(tenant, null, "console.fed.example").block();
        assertThat(authorize(http, "https://console.fed.example/callback")).as("declared domain: login page").isEqualTo(200);
        assertThat(authorize(http, CALLBACK)).as("the existing redirects remain").isEqualTo(200);
        ClientRepresentation client = admin.realm(SP).clients().findByClientId(APP).getFirst();
        assertThat(client.getWebOrigins()).contains("https://console.fed.example");

        themes.applyCustomDomain(tenant, "console.fed.example", "data.fed.example").block();
        assertThat(authorize(http, "https://console.fed.example/callback")).as("old domain removed").isEqualTo(400);
        assertThat(authorize(http, "https://data.fed.example/")).isEqualTo(200);

        themes.applyCustomDomain(tenant, "data.fed.example", null).block();
        assertThat(authorize(http, "https://data.fed.example/")).as("domain deleted").isEqualTo(400);
        assertThat(admin.realm(SP).clients().findByClientId(APP).getFirst().getRedirectUris()).containsExactly(CALLBACK);
    }

    @Test
    @Order(7)
    @DisplayName("second DK1 review: on the first pass through an identity provider, the person does not choose their name (it becomes that of their Kerberos principal); without the fix, they chose it")
    void theUsernameIsNotChosenAtTheFirstBrokerLogin() throws Exception {
        String certificate = signingCertificate(IDP);
        IdentityProvider saml = provider("saml", "SAML IdP of the first brokering", Map.of(
                "sso_url", baseUrl + "/realms/" + IDP + "/protocol/saml",
                "entity_id", baseUrl + "/realms/" + IDP,
                "signing_certificate", certificate,
                "name_id_format", "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified"), null, null);
        adapter.createIdentityProvider(tenant, saml).block();
        String carolPassword = UUID.randomUUID().toString();
        String davePassword = UUID.randomUUID().toString();
        // Without an address: Keycloak shows the "Review Profile" form (the "missing" mode of the first broker login
        // flow).
        idpUser("carol", carolPassword);
        idpUser("dave", davePassword);

        // The realm as Keycloak creates it (before the fix): the name is EDITABLE at the first brokering.
        samlBrowserLogin(saml.getId(), "carol", carolPassword, "forged-carol");
        // Renaming through the admin API was ALREADY refused (editUsernameAllowed false): the fix changes nothing there.
        UserRepresentation carol = admin.realm(SP).users().search("forged-carol", true).getFirst();
        carol.setUsername("carol.renamed");
        assertThatThrownBy(() -> admin.realm(SP).users().get(carol.getId()).update(carol))
                .isInstanceOf(jakarta.ws.rs.BadRequestException.class);

        assertThat(graal.systems.tenant.identity.keycloak.UsernameNotEditable.ensure(admin.realm(SP))).isNotEmpty();
        assertThat(graal.systems.tenant.identity.keycloak.UsernameNotEditable.ensure(admin.realm(SP))).as("idempotent").isEmpty();
        assertThat(admin.realm(SP).users().userProfile().getConfiguration().getAttribute("username").getPermissions().getEdit())
                .containsExactly("admin");

        samlBrowserLogin(saml.getId(), "dave", davePassword, "forged-dave");
        assertThat(admin.realm(SP).users().search("forged-dave", true)).as("the chosen name is not taken").isEmpty();
        UserRepresentation dave = admin.realm(SP).users().search("dave", true).stream().findFirst().orElseThrow();
        assertThat(admin.realm(SP).users().get(dave.getId()).getFederatedIdentity())
                .singleElement().satisfies(link -> assertThat(link.getIdentityProvider()).isEqualTo(saml.getId()));
        // Administration (graal-api, SCIM) still names an account it CREATES; renaming remains refused, as before.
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

    /**
     * Status of the OIDC authorization request of client {@link #APP} for this redirect (200 = form, 400 =
     * refused).
     */
    static int authorize(HttpClient http, String redirectUri) throws Exception {
        URI uri = URI.create(baseUrl + "/realms/" + SP + "/protocol/openid-connect/auth?" + form(Map.of(
                "client_id", APP, "redirect_uri", redirectUri, "response_type", "code", "scope", "openid")));
        return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    // --- tooling -----------------------------------------------------------------------------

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
     * A minimal browser: follows redirects by hand, submits auto-posted forms (SAML request
     * and response), fills in the IdP's sign-in form and the first brokering one, until the
     * redirect to the application that carries the code.
     */
    static String samlBrowserLogin(String alias, String username, String password) throws Exception {
        return samlBrowserLogin(alias, username, password, null);
    }

    /**
     * As above; {@code chosenUsername} non-null: the person replaces the name proposed on the first
     * brokering form (once; a form rendered again keeps what Keycloak puts in it).
     */
    static String samlBrowserLogin(String alias, String username, String password, String chosenUsername) throws Exception {
        boolean chosen = false;
        // A MANUAL cookie jar: Keycloak sets its session cookies with SameSite=None; Secure, which the
        // JDK's CookieManager never sends back over http:// (a browser does, on localhost).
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
                    assertThat(query).as("redirection final %s", target).containsKey("code");
                    return query.get("code");
                }
                next = target;
                response = send(http, jar, HttpRequest.newBuilder(next).GET());
                continue;
            }
            assertThat(response.statusCode()).as("step %d of %s: %s", step, next, response.body()).isEqualTo(200);
            Matcher form = FORM.matcher(response.body());
            assertThat(form.find()).as("a form at step %d (%s): %s", step, next, response.body()).isTrue();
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
                // The first brokering form (Review Profile): the person puts the name of their choice there. Once the
                // fix is in, the field is no longer rendered; we send it anyway (Keycloak renders the form again,
                // error-user-attribute-read-only, then the brokering goes through under the name given by the IdP).
                fields.put("username", chosenUsername);
                chosen = true;
            }
            // First brokering form (profile review): we keep what the IdP gave, and complete it.
            fields.computeIfPresent("email", (k, v) -> v.isBlank() ? username + "@idp.graal.test" : v);
            fields.computeIfPresent("firstName", (k, v) -> v.isBlank() ? "Bob" : v);
            fields.computeIfPresent("lastName", (k, v) -> v.isBlank() ? "Saml" : v);
            next = action;
            response = send(http, jar, HttpRequest.newBuilder(action)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
        }
        throw new AssertionError("the SAML journey did not complete in 20 steps");
    }

    /**
     * The jar is indexed by PATH then name: the tenant's realm and the SAML IdP's live on the
     * same host and set the same cookie names (AUTH_SESSION_ID, KC_RESTART) under different
     * paths (/realms/<realm>/) — a jar by name alone overwrote one's session with the other's.
     */
    static HttpResponse<String> send(HttpClient http, Map<String, String> jar, HttpRequest.Builder request) throws Exception {
        HttpRequest built = request.build();
        String path = built.uri().getPath() == null || built.uri().getPath().isEmpty() ? "/" : built.uri().getPath();
        Map<String, String> sent = new LinkedHashMap<>();
        jar.entrySet().stream()
                .filter(e -> path.startsWith(e.getKey().substring(0, e.getKey().indexOf('|'))))
                // the longest path first: it wins when names are equal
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
