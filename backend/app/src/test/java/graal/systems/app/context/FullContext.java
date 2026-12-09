package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import graal.systems.app.liquibase.GraalMigrations;
import com.sun.net.httpserver.HttpServer;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * L'environnement du <strong>vrai</strong> contexte de {@code graal-api} en test : une base
 * PostgreSQL jetable (Testcontainers) et un Keycloak simule, reduit a ce que la chaine de securite
 * lui demande — les cles publiques d'un realm ({@code /realms/<realm>/protocol/openid-connect/certs}).
 *
 * <h2>Pourquoi un Keycloak simule suffit</h2>
 * <p>{@code TenantBasedReactiveAuthenticationManagerResolver} ne parle a Keycloak que pour
 * telecharger le JWKS du realm (et, pour un administrateur federe, l'echange de jeton du broker,
 * que ces tests n'utilisent pas). Avec {@code keycloak.jwks-endpoint} pose, il construit son
 * decodeur par {@code NimbusJwtDecoder.withJwkSetUri(...)} : un serveur HTTP local qui rend une
 * cle RSA generee ici, et des jetons signes par cette cle, font passer la verification de signature,
 * d'expiration et d'emetteur EXACTEMENT comme en production. Rien n'est court-circuite.</p>
 *
 * <p>Ce serveur est celui du JDK ({@link HttpServer}), pas {@code okhttp3.mockwebserver} : en 4.x,
 * {@code MockWebServer} herite d'une regle JUnit 4 et tire {@code junit:junit} sur le classpath de
 * test. Surefire y detecte alors le moteur vintage et lit {@code groups}/{@code excludedGroups}
 * comme des categories JUnit 4, plus comme des tags : l'execution bloquante {@code gardes}
 * (tag {@code garde}) ne trouvait plus aucun test (mesure au C7, 2026-09-28).</p>
 *
 * <h2>Pourquoi des singletons</h2>
 * <p>Le conteneur, le serveur et la cle sont partages par toutes les classes de test qui montent le
 * contexte complet (contexte de Spring mis en cache, base migree une fois). Ils vivent le temps de la
 * JVM de test ; Testcontainers (Ryuk) retire le conteneur a la sortie. Aucun conteneur existant sur
 * le poste n'est touche : Testcontainers ne supprime que ce qu'il a cree.</p>
 */
public final class FullContext {

    /** L'origine publique de Keycloak : c'est elle qui fait l'{@code iss} des jetons. */
    public static final String ISSUER_ORIGIN = "http://keycloak.graal.test";

    /** Le client OIDC de la console : {@code azp} = lui => jeton d'UTILISATEUR. */
    public static final String UI_CLIENT = "graal-ui";

    /** Image deja presente sur le poste (aucun pull) ; meme majeure que la base de dev. */
    private static final String POSTGRES_IMAGE = "postgres:16-alpine";

    private static final Pattern CERTS = Pattern.compile("^/realms/([^/]+)/protocol/openid-connect/certs$");

    private static PostgreSQLContainer postgres;
    private static Database database;
    private static HttpServer keycloak;
    private static RSAKey key;
    private static final AtomicInteger JWKS_CALLS = new AtomicInteger();

    private FullContext() {
    }

    /** {@code exploitant-de-test.properties} : les défauts d'avant DP-1, posés explicitement (ordre du fichier). */
    static Map<String, String> operatorDefaults() {
        java.util.Properties file = new java.util.Properties();
        try (java.io.InputStream in = FullContext.class.getResourceAsStream("/exploitant-de-test.properties")) {
            file.load(new java.io.InputStreamReader(java.util.Objects.requireNonNull(in, "exploitant-de-test.properties"),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        Map<String, String> out = new java.util.TreeMap<>();
        file.stringPropertyNames().forEach(name -> out.put(name, file.getProperty(name)));
        return out;
    }

    /** Demarre (une fois) la base et le Keycloak simule, et pose les proprietes du contexte. */
    public static synchronized void register(DynamicPropertyRegistry registry) {
        properties().forEach((name, value) -> registry.add(name, () -> value));
    }

    /** Les proprietes du contexte complet, pour un {@code SpringApplication} lance a la main. */
    public static synchronized Map<String, String> properties() {
        start();
        String keycloakUrl = "http://" + keycloak.getAddress().getAddress().getHostAddress() + ":" + keycloak.getAddress().getPort();
        Map<String, String> properties = new java.util.LinkedHashMap<>();
        // DP-1 (2026-11-12) : registre et images de l'exploitant, que le code ne porte plus par défaut.
        properties.putAll(operatorDefaults());
        properties.put("spring.r2dbc.url", database.r2dbcUrl());
        properties.put("spring.r2dbc.username", database.username());
        properties.put("spring.r2dbc.password", database.password());
        properties.put("graal.liquibase.jdbc-url", database.jdbcUrl());
        // SEC-8 (2026-10-06) : POST /tickets est limité à 5 par minute et par adresse ; les balayages du harnais
        // l'appellent depuis la même « adresse » (aucun X-Real-IP) — la limite elle-même : TicketCreationRateLimitTest.
        properties.put("graal.security.ticket-creation.max-attempts-per-minute", "1000");
        properties.put("graal.security.ticket-creation.max-attempts-per-minute-global", "1000");
        // Lot KG2c : les routes me/* et le relais KKDCP sont bornés par minute ; le harnais les appelle depuis les mêmes
        // utilisateurs et la même « adresse ». Le budget des proxyId INCONNUS reste bas : ManagedKdcSsoContextTest le mesure (429).
        properties.put("graal.kerberos.rate.me-per-minute", "10000");
        properties.put("graal.kerberos.rate.proxy-per-client-per-minute", "10000");
        properties.put("graal.kerberos.rate.proxy-per-kdc-per-minute", "10000");
        properties.put("graal.kerberos.rate.proxy-global-per-minute", "40");
        // Lot DK1 : la synchronisation des utilisateurs avec les KDC gérés tourne chaque minute sur le leader ; dans le harnais,
        // elle créerait d'avance les principaux des utilisateurs semés pendant les tests KG2b. Les tests de DK1 l'appellent.
        properties.put("graal.kerberos.kdc.user-sync.enabled", "false");
        properties.put("keycloak.auth-endpoint", ISSUER_ORIGIN);
        properties.put("keycloak.issuers", ISSUER_ORIGIN);
        properties.put("keycloak.jwks-endpoint", keycloakUrl);
        properties.put("keycloak.backchannel-endpoint", keycloakUrl);
        properties.put("keycloak.ui-client-id", UI_CLIENT);
        // Le coffre des locataires refuse de demarrer sans sel (ADR 0015). Valeur de TEST, sans
        // aucune portee : la base est jetable et detruite a la fin de la JVM.
        properties.put("graal.secrets.salt-key", "sel-de-test-du-contexte-complet");
        // ADR 0028 : la clé des espaces de travail (cookie de session, identifiant dérivé de l'outil).
        properties.put("platform.workspace.proxy-cookie-secret", "cle-des-espaces-du-contexte-complet");
        properties.put("platform.workspace.domain", "ws.graal.test");
        // SEC-8 (2026-10-06) : le défi ALTCHA des tickets sans compte ; petit travail, pour que les tests le résolvent vite.
        properties.put("graal.support.altcha.hmac-key", "cle-altcha-du-contexte-complet-de-test");
        properties.put("graal.support.altcha.max-number", "2000");
        // L01 vague 2 (ADR 0038) : l'émetteur des factures et le créancier SEPA de l'opérateur (valeurs de TEST,
        // IBAN de l'exemple officiel d'ISO 13616) — sans eux, le fichier pain.008 répond 400.
        properties.put("graal.billing.us.name", "Operateur graal de test");
        properties.put("graal.billing.us.country-code", "FR");
        properties.put("graal.billing.us.vat-id", "FR00123456789");
        properties.put("graal.billing.bank.iban", "FR7630006000011234567890189");
        properties.put("graal.billing.bank.bic", "AGRIFRPP");
        properties.put("graal.billing.sepa-creditor-identifier", "FR12ZZZ123456");
        properties.put("graal.billing.issuer-siren", "123456789");
        // ADR 0089 : le contexte partagé est celui de l'ÉDITEUR (saas) — les tests de facturation y émettent, paient et
        // annulent des factures. Le défaut de l'application (self-hosted) a son propre contexte :
        // BillingSelfHostedContextTest. L'émission AUTOMATIQUE est coupée ici : à l'heure réelle, elle facturerait le
        // mois précédent des locataires de test au milieu d'un autre test (MonthlyInvoiceIssuerTest l'éprouve).
        properties.put("graal.billing.mode", "saas");
        properties.put("graal.billing.invoices.auto.enabled", "false");
        // Aucun SMTP en test (localhost:587) : un poste qui JETTE les paquets vers ce port au lieu de les refuser (mesuré
        // le 2026-10-26 sous WSL : 127.0.0.1:587 muet 40 s, ::1 refusé en 0,1 s) faisait attendre chaque courriel de
        // facture les 10 s de connexion de l'application — trois à la suite dépassaient les 30 s des appels de test.
        properties.put("spring.mail.properties.mail.smtp.connectiontimeout", "500");
        properties.put("spring.mail.properties.mail.smtp.timeout", "500");
        properties.put("spring.mail.properties.mail.smtp.writetimeout", "500");
        // ADR 0080 : le fournisseur de PLATEFORME de la passerelle LLM est un faux serveur OpenAI déterministe.
        properties.put("graal.ai.platform-provider.url", FakeLlmServer.get().baseUrl());
        properties.put("graal.ai.platform-provider.chat-models", FakeLlmServer.CHAT_MODEL + ",panne");
        properties.put("graal.ai.platform-provider.embedding-models", FakeLlmServer.EMBEDDING_MODEL);
        // Lot L07 : graal-api refuse les adresses privées ; le harnais ouvre CELLE du poste (/32), pour que
        // le test et l'inspection d'une connexion joignent une vraie base (DataConnectionContextTest).
        hostAddress().ifPresent(ip -> properties.put("graal.connections.allowed-cidrs", ip + "/32"));
        // Fermer un contexte coutait 2 s (mesure le 2026-11-03, run graal-api-rffbr) : ReactorResourceFactory
        // libere les boucles Netty GLOBALES avec la periode de silence par defaut de Reactor Netty (2 s), et
        // bloque dessus. Soixante fermetures dans FeatureFlagsContractTest (2 min), et la quinzaine de
        // contextes mis en cache fermes un par un par le crochet d'arret de la JVM de test : 2,5 s chacun,
        // au point que surefire tuait le fork apres 30 s (« Surefire is going to kill self fork JVM »).
        // Aucune requete ne traine a la fermeture d'un contexte de test : zero suffit.
        properties.put("spring.reactor.netty.shutdown-quiet-period", "0s");
        // Arret IMMEDIAT, comme FeatureFlagsContractTest le pose deja (2026-10-03) : GracefulShutdown.abort() de
        // Spring Boot 4.1.1 peut boucler pour toujours (docs/handoff/spring-boot-graceful-shutdown-abort.md), et
        // aucun test du contexte complet ne mesure l'arret gracieux.
        properties.put("server.shutdown", "immediate");
        return properties;
    }

    /**
     * Une adresse IPv4 privée de ce poste (pas la boucle locale, que rien ne rouvre) : les ports
     * publiés par Docker y répondent. Vide sur un poste sans interface privée.
     */
    public static java.util.Optional<String> hostAddress() {
        try {
            for (java.net.NetworkInterface nic : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress a : java.util.Collections.list(nic.getInetAddresses())) {
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return java.util.Optional.of(a.getHostAddress());
                    }
                }
            }
        } catch (java.net.SocketException e) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.empty();
    }

    /** L'URL JDBC de la base du contexte (pour joindre la base « comme une source externe »). */
    public static String jdbcUrl() {
        start();
        return database.jdbcUrl();
    }

    public static String databaseUser() {
        start();
        return database.username();
    }

    public static String databasePassword() {
        start();
        return database.password();
    }

    private static void start() {
        if (database != null) {
            return;
        }
        try {
            key = new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).keyID("graal-test").generate();
        } catch (Exception e) {
            throw new IllegalStateException("generation de la cle RSA de test", e);
        }
        byte[] jwks = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);

        try {
            keycloak = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        keycloak.createContext("/", exchange -> {
            try (exchange) {
                Matcher matcher = CERTS.matcher(exchange.getRequestURI().getPath());
                if (!matcher.matches()) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                JWKS_CALLS.incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                try (OutputStream body = exchange.getResponseBody()) {
                    body.write(jwks);
                }
            }
        });
        keycloak.start();

        database = Database.external().orElseGet(() -> {
            // max_connections : chaque contexte mis en cache par Spring garde son pool R2DBC et sa connexion
            // LISTEN ; avec les lots du 2026-10-14 (ai, orchestration, connexions…), les 100 connexions par
            // défaut de PostgreSQL ne suffisent plus (« sorry, too many clients already »).
            postgres = new PostgreSQLContainer(POSTGRES_IMAGE)
                    .withDatabaseName("graal")
                    .withUsername("graal")
                    .withPassword("graal")
                    .withCommand("postgres", "-c", "max_connections=500");
            postgres.start();
            return new Database(postgres.getJdbcUrl(), "r2dbc:postgresql://" + postgres.getHost() + ":"
                    + postgres.getMappedPort(5432) + "/" + postgres.getDatabaseName() + "?sslMode=disable",
                    postgres.getUsername(), postgres.getPassword());
        });
    }

    /**
     * La base du contexte. Par defaut un conteneur Testcontainers ; sinon, si
     * {@code GRAAL_TEST_POSTGRES_URL} ({@code jdbc:postgresql://hote:port/base}),
     * {@code GRAAL_TEST_POSTGRES_USER} et {@code GRAAL_TEST_POSTGRES_PASSWORD} sont poses
     * (environnement ou proprietes systeme du meme nom en minuscules pointees), une base EXTERNE —
     * pour une CI sans Docker, avec un PostgreSQL de service. <strong>Une base jetable
     * uniquement</strong> : ces tests y jouent les migrations et y ecrivent des locataires.
     */
    record Database(String jdbcUrl, String r2dbcUrl, String username, String password) {

        static java.util.Optional<Database> external() {
            String url = setting("GRAAL_TEST_POSTGRES_URL");
            if (url == null || url.isBlank()) {
                return java.util.Optional.empty();
            }
            String r2dbc = url.replaceFirst("^jdbc:", "r2dbc:") + (url.contains("?") ? "&" : "?") + "sslMode=disable";
            // Mot de passe vide admis : un PostgreSQL de service en « trust » sur 127.0.0.1 (le
            // sidecar de la Task Tekton graal-maven-verify) n'en demande pas, et git n'en porte aucun.
            return java.util.Optional.of(new Database(url, r2dbc,
                    java.util.Objects.requireNonNullElse(setting("GRAAL_TEST_POSTGRES_USER"), "postgres"),
                    java.util.Objects.requireNonNullElse(setting("GRAAL_TEST_POSTGRES_PASSWORD"), "")));
        }

        private static String setting(String name) {
            String value = System.getenv(name);
            return value != null ? value : System.getProperty(name.toLowerCase(java.util.Locale.ROOT).replace('_', '.'));
        }
    }

    private static boolean migrated;

    /**
     * Joue les neuf migrations sur la base, par {@link GraalMigrations} — la classe que
     * l'application utilise, avec le contexte de seed {@code graal}. Idempotent : sur une base deja
     * migree (par un contexte complet demarre avant), Liquibase ne fait que verifier.
     */
    public static synchronized void migrate() {
        start();
        if (migrated) {
            return;
        }
        try {
            GraalMigrations migrations = new GraalMigrations(
                    new SimpleDriverDataSource(new org.postgresql.Driver(), database.jdbcUrl(),
                            database.username(), database.password()),
                    "graal", Map.of());
            migrations.setResourceLoader(new DefaultResourceLoader());
            migrations.afterPropertiesSet();
        } catch (Exception e) {
            throw new IllegalStateException("migrations de la base de test", e);
        }
        migrated = true;
    }

    /** Deux locataires jetables, chacun son realm : ceux des cas d'acces croise. */
    public static final String TENANT_A = "c7-locataire-a";

    /** Une identité du locataire A, sans affectation : la route de rotation doit la refuser à qui n'a pas IDENTITY_EDIT. */
    public static final String IDENTITY_A = "c7-identite-a";
    public static final String TENANT_B = "c7-locataire-b";
    public static final String REALM_A = "c7-realm-a";
    public static final String REALM_B = "c7-realm-b";

    /** Le locataire plateforme du seed Liquibase, celui du jeton {@link #platformAdminToken()}. */
    public static final String ADMIN_TENANT = "graal-admin";
    public static final String ADMIN_PROJECT = "c7-projet-admin";
    public static final String ADMIN_INFRASTRUCTURE = "c7-infra";

    private static boolean seeded;

    /**
     * Deux locataires, un utilisateur administrateur de chacun ({@code sub-a}, {@code sub-b}), une
     * utilisatrice de A SANS aucune affectation ({@code sub-c}), un projet chacun ; et, dans le
     * locataire plateforme {@value #ADMIN_TENANT}, un projet et une infrastructure privee. Ecrit en SQL, pas
     * par l'API : creer un locataire par l'API cree un realm Keycloak, que ces tests n'ont pas.
     * Sur une base migree ({@link #migrate()} ou un contexte complet deja demarre), une seule fois
     * par JVM ; idempotent sur une base qui l'a deja ({@code on conflict do nothing}).
     */
    public static synchronized void seedTwoTenants() {
        if (seeded) {
            return;
        }
        sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT_A + "', 'standard', 'Locataire A', '" + REALM_A + "', 'free', 'a@graal.test', 'A', '{}', now(), now()), "
                        + "('" + TENANT_B + "', 'standard', 'Locataire B', '" + REALM_B + "', 'free', 'b@graal.test', 'B', '{}', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-a', '" + TENANT_A + "', 'sub-a', 'alice', '***************', 'alice@graal.test', false, now(), now()), "
                        + "('c7-user-b', '" + TENANT_B + "', 'sub-b', 'bob', '***************', 'bob@graal.test', false, now(), now()), "
                        // Carole : utilisatrice du locataire A, SANS aucune affectation.
                        + "('c7-user-c', '" + TENANT_A + "', 'sub-c', 'carole', '***************', 'carole@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                // Tenant Administrator (CommonRoles.TENANT_ADMINISTRATOR) de SON locataire, et de lui seul.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-a', '" + TENANT_A + "', '0000-0000-0000-0001', 'c7-user-a', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('c7-ra-b', '" + TENANT_B + "', '0000-0000-0000-0001', 'c7-user-b', 'user', '" + TENANT_B + "', 'tenant', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('c7-projet-a', '" + TENANT_A + "', 'Projet A', 'le projet du locataire A', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                        + "('c7-projet-b', '" + TENANT_B + "', 'Projet B', 'le projet du locataire B', 'user', now(), now(), false, false, '#0b0b0b', 'c7-user-b'), "
                        // Le projet du locataire PLATEFORME : celui que la matrice des drapeaux
                        // interroge avec le jeton platform-admin (banniere, stockage de projets).
                        + "('" + ADMIN_PROJECT + "', '" + ADMIN_TENANT + "', 'Projet plateforme', 'le projet de graal-admin', 'user', now(), now(), false, false, '#0c0c0c', 'c7-admin') "
                        + "on conflict do nothing",
                // Une infrastructure PRIVEE de graal-admin : la matrice y lit la capacite
                // (baremetal-k8s) et les IP publiques (public-ips). Aucune n'est seedee par Liquibase.
                // Cible « admin », PAS « kubernetes » : le RunEventWatcher surveille toute
                // infrastructure Kubernetes, et un client sans kubeconfig lirait celui du poste —
                // un cluster reel. Une cible admin n'est surveillee par personne.
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + ADMIN_INFRASTRUCTURE + "', '" + ADMIN_TENANT + "', 'private', 'eu-west-3', 'FR', 'Infrastructure C7', "
                        + "'celle de la matrice des drapeaux', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false) "
                        + "on conflict do nothing",
                // Une IDENTITE du locataire A : cible de la route de rotation (rotateIdentitySecret).
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + IDENTITY_A + "', '" + TENANT_A + "', 'internal', 'runner A', 'identite de test', "
                        + "'secret-initial-de-test', now(), now(), '{}', '{}', false) "
                        + "on conflict do nothing");
        seeded = true;
    }

    /** Nombre de telechargements du JWKS : preuve que la signature est verifiee par le vrai chemin. */
    public static int jwksCalls() {
        return JWKS_CALLS.get();
    }

    /** Execute du SQL sur la base du contexte (donnees de test : locataires, utilisateurs, roles). */
    public static void sql(String... statements) {
        start();
        try (Connection connection = DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Une connexion JDBC à la base du contexte, que l'appelant garde ouverte (tenir un verrou, par exemple). */
    public static Connection connection() throws SQLException {
        start();
        return DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
    }

    /** Lit une valeur texte (première colonne, première ligne) sur la base du contexte. */
    public static String queryString(String sql) {
        start();
        try (Connection connection = DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
             Statement statement = connection.createStatement();
             java.sql.ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Un jeton d'UTILISATEUR de la console ({@code azp} = {@value #UI_CLIENT}) dans {@code realm}. */
    public static String userToken(String realm, String subject) {
        return token(realm, subject, UI_CLIENT, Map.of());
    }

    /** Un jeton MACHINE ({@code client_credentials}) : ni {@code user}, ni {@code azp} de la console. */
    public static String clientToken(String realm, String clientId) {
        return token(realm, "service-account-" + clientId, clientId, Map.of());
    }

    /**
     * Le jeton machine du realm PLATEFORME ({@code admin}) portant le role realm
     * {@code platform-admin} : le seul jeton client qui garde un blanc-seing
     * ({@code AbstractRbacService#isInternalPlatformToken}). A presenter avec
     * {@code X-Tenant: graal-admin}, le locataire plateforme du seed.
     */
    public static String platformAdminToken() {
        return token("admin", "service-account-graal-internal", "graal-internal",
                Map.of("realm_access", Map.of("roles", List.of("platform-admin"))));
    }

    public static String token(String realm, String subject, String azp, Map<String, Object> claims) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(ISSUER_ORIGIN + "/realms/" + realm)
                .subject(subject)
                .audience(List.of("account"))
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)))
                .jwtID(UUID.randomUUID().toString())
                .claim("azp", azp)
                .claim("typ", "Bearer");
        claims.forEach(builder::claim);
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build(),
                    builder.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException("signature du jeton de test", e);
        }
    }
}
