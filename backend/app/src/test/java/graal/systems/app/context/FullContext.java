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
 * The environment of the <strong>real</strong> {@code graal-api} context in tests: a throwaway
 * PostgreSQL database (Testcontainers) and a simulated Keycloak, reduced to what the security chain
 * asks of it — the public keys of a realm ({@code /realms/<realm>/protocol/openid-connect/certs}).
 *
 * <h2>Why a simulated Keycloak is enough</h2>
 * <p>{@code TenantBasedReactiveAuthenticationManagerResolver} only talks to Keycloak to
 * download the realm's JWKS (and, for a federated administrator, the broker token exchange,
 * which these tests do not use). With {@code keycloak.jwks-endpoint} set, it builds its
 * decoder with {@code NimbusJwtDecoder.withJwkSetUri(...)}: a local HTTP server that returns an
 * RSA key generated here, and tokens signed with that key, pass the signature,
 * expiry and issuer verification EXACTLY as in production. Nothing is short-circuited.</p>
 *
 * <p>That server is the JDK one ({@link HttpServer}), not {@code okhttp3.mockwebserver}: in 4.x,
 * {@code MockWebServer} inherits from a JUnit 4 rule and pulls {@code junit:junit} onto the test
 * classpath. Surefire then detects the vintage engine there and reads {@code groups}/{@code excludedGroups}
 * as JUnit 4 categories, no longer as tags: the blocking execution {@code guards}
 * (tag {@code guard}) no longer found any test (measured at C7, 2026-09-28).</p>
 *
 * <h2>Why singletons</h2>
 * <p>The container, the server and the key are shared by all the test classes that bring up the
 * full context (Spring context cached, database migrated once). They live as long as the
 * test JVM; Testcontainers (Ryuk) removes the container on exit. No existing container on
 * the workstation is touched: Testcontainers only removes what it created.</p>
 */
public final class FullContext {

    /** The public origin of Keycloak: it is what makes the {@code iss} of the tokens. */
    public static final String ISSUER_ORIGIN = "http://keycloak.graal.test";

    /** The console's OIDC client: {@code azp} = it => USER token. */
    public static final String UI_CLIENT = "graal-ui";

    /** Image already present on the workstation (no pull); same major as the dev database. */
    private static final String POSTGRES_IMAGE = "postgres:16-alpine";

    private static final Pattern CERTS = Pattern.compile("^/realms/([^/]+)/protocol/openid-connect/certs$");

    private static PostgreSQLContainer postgres;
    private static Database database;
    private static HttpServer keycloak;
    private static RSAKey key;
    private static final AtomicInteger JWKS_CALLS = new AtomicInteger();

    private FullContext() {
    }

    /** {@code test-operator.properties}: the pre-DP-1 defaults, set explicitly (file order). */
    static Map<String, String> operatorDefaults() {
        java.util.Properties file = new java.util.Properties();
        try (java.io.InputStream in = FullContext.class.getResourceAsStream("/test-operator.properties")) {
            file.load(new java.io.InputStreamReader(java.util.Objects.requireNonNull(in, "test-operator.properties"),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        Map<String, String> out = new java.util.TreeMap<>();
        file.stringPropertyNames().forEach(name -> out.put(name, file.getProperty(name)));
        return out;
    }

    /** Starts (once) the database and the simulated Keycloak, and sets the context properties. */
    public static synchronized void register(DynamicPropertyRegistry registry) {
        properties().forEach((name, value) -> registry.add(name, () -> value));
    }

    /** The properties of the full context, for a {@code SpringApplication} started by hand. */
    public static synchronized Map<String, String> properties() {
        start();
        String keycloakUrl = "http://" + keycloak.getAddress().getAddress().getHostAddress() + ":" + keycloak.getAddress().getPort();
        Map<String, String> properties = new java.util.LinkedHashMap<>();
        // DP-1 (2026-11-12): the operator's registry and images, which the code no longer carries by default.
        properties.putAll(operatorDefaults());
        properties.put("spring.r2dbc.url", database.r2dbcUrl());
        properties.put("spring.r2dbc.username", database.username());
        properties.put("spring.r2dbc.password", database.password());
        properties.put("graal.liquibase.jdbc-url", database.jdbcUrl());
        // SEC-8 (2026-10-06): POST /tickets is limited to 5 per minute and per address; the harness sweeps
        // call it from the same "address" (no X-Real-IP) — the limit itself: TicketCreationRateLimitTest.
        properties.put("graal.security.ticket-creation.max-attempts-per-minute", "1000");
        properties.put("graal.security.ticket-creation.max-attempts-per-minute-global", "1000");
        // Lot KG2c: the me/* routes and the KKDCP relay are bounded per minute; the harness calls them from the same
        // users and the same "address". The budget for UNKNOWN proxyIds remains low: ManagedKdcSsoContextTest measures it (429).
        properties.put("graal.kerberos.rate.me-per-minute", "10000");
        properties.put("graal.kerberos.rate.proxy-per-client-per-minute", "10000");
        properties.put("graal.kerberos.rate.proxy-per-kdc-per-minute", "10000");
        properties.put("graal.kerberos.rate.proxy-global-per-minute", "40");
        // Lot DK1: the synchronization of users with the managed KDCs runs every minute on the leader; in the harness,
        // it would create in advance the principals of the users seeded during the KG2b tests. The DK1 tests call it.
        properties.put("graal.kerberos.kdc.user-sync.enabled", "false");
        properties.put("keycloak.auth-endpoint", ISSUER_ORIGIN);
        properties.put("keycloak.issuers", ISSUER_ORIGIN);
        properties.put("keycloak.jwks-endpoint", keycloakUrl);
        properties.put("keycloak.backchannel-endpoint", keycloakUrl);
        properties.put("keycloak.ui-client-id", UI_CLIENT);
        // The tenant vault refuses to start without a salt (ADR 0015). TEST value, without
        // any bearing: the database is throwaway and destroyed at the end of the JVM.
        properties.put("graal.secrets.salt-key", "full-context-test-salt");
        // ADR 0028: the workspaces key (session cookie, derived tool credential).
        properties.put("platform.workspace.proxy-cookie-secret", "full-context-workspace-key");
        properties.put("platform.workspace.domain", "ws.graal.test");
        // SEC-8 (2026-10-06): the ALTCHA challenge of tickets without an account; small work, so that tests solve it
        //     quickly.
        properties.put("graal.support.altcha.hmac-key", "full-context-altcha-test-key-long-enough");
        properties.put("graal.support.altcha.max-number", "2000");
        // L01 wave 2 (ADR 0038): the invoice issuer and SEPA creditor of the operator (TEST values,
        // IBAN from the official ISO 13616 example) — without them, the pain.008 file answers 400.
        properties.put("graal.billing.us.name", "graal test operator");
        properties.put("graal.billing.us.country-code", "FR");
        properties.put("graal.billing.us.vat-id", "FR00123456789");
        properties.put("graal.billing.bank.iban", "FR7630006000011234567890189");
        properties.put("graal.billing.bank.bic", "AGRIFRPP");
        properties.put("graal.billing.sepa-creditor-identifier", "FR12ZZZ123456");
        properties.put("graal.billing.issuer-siren", "123456789");
        // ADR 0089: the shared context is that of the VENDOR (saas) — the billing tests issue, pay and
        // cancel invoices there. The application default (self-hosted) has its own context:
        // BillingSelfHostedContextTest. AUTOMATIC issuing is disabled here: at the real hour, it would invoice the
        // previous month of the test tenants in the middle of another test (MonthlyInvoiceIssuerTest exercises it).
        properties.put("graal.billing.mode", "saas");
        properties.put("graal.billing.invoices.auto.enabled", "false");
        // No SMTP in tests (localhost:587): a workstation that DROPS packets to that port instead of refusing them
        // (measured on 2026-10-26 under WSL: 127.0.0.1:587 silent for 40 s, ::1 refused in 0.1 s) made each invoice
        // email wait the application's 10 s connection timeout — three in a row exceeded the 30 s of the test calls.
        properties.put("spring.mail.properties.mail.smtp.connectiontimeout", "500");
        properties.put("spring.mail.properties.mail.smtp.timeout", "500");
        properties.put("spring.mail.properties.mail.smtp.writetimeout", "500");
        // ADR 0080: the PLATFORM provider of the LLM gateway is a deterministic fake OpenAI server.
        properties.put("graal.ai.platform-provider.url", FakeLlmServer.get().baseUrl());
        properties.put("graal.ai.platform-provider.chat-models", FakeLlmServer.CHAT_MODEL + ",outage");
        properties.put("graal.ai.platform-provider.embedding-models", FakeLlmServer.EMBEDDING_MODEL);
        // Lot L07: graal-api refuses private addresses; the harness opens THAT of the workstation (/32), so that
        // the test and inspection of a connection reach a real database (DataConnectionContextTest).
        hostAddress().ifPresent(ip -> properties.put("graal.connections.allowed-cidrs", ip + "/32"));
        // Closing a context cost 2 s (measured on 2026-11-03, run graal-api-rffbr): ReactorResourceFactory
        // releases the GLOBAL Netty loops with Reactor Netty's default quiet period (2 s), and
        // blocks on it. Sixty closings in FeatureFlagsContractTest (2 min), and the fifteen or so
        // cached contexts closed one by one by the shutdown hook of the test JVM: 2.5 s each,
        // to the point that surefire killed the fork after 30 s ("Surefire is going to kill self fork JVM").
        // No request lingers when a test context closes: zero is enough.
        properties.put("spring.reactor.netty.shutdown-quiet-period", "0s");
        // IMMEDIATE shutdown, as FeatureFlagsContractTest already sets it (2026-10-03): Spring Boot 4.1.1's
        // GracefulShutdown.abort() can loop forever (docs/handoff/spring-boot-graceful-shutdown-abort.md), and
        // no full context test measures graceful shutdown.
        properties.put("server.shutdown", "immediate");
        return properties;
    }

    /**
     * A private IPv4 address of this workstation (not the loopback, which nothing reopens): the ports
     * published by Docker answer there. Empty on a workstation without a private interface.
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

    /** The JDBC URL of the context database (to reach the database "as an external source"). */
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
            throw new IllegalStateException("generation of the test RSA key", e);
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
            // max_connections: each context cached by Spring keeps its R2DBC pool and its LISTEN
            // connection; with the lots of 2026-10-14 (ai, orchestration, connections…), PostgreSQL's default
            // 100 connections are no longer enough ("sorry, too many clients already").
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
     * The context database. By default a Testcontainers container; otherwise, if
     * {@code GRAAL_TEST_POSTGRES_URL} ({@code jdbc:postgresql://host:port/base}),
     * {@code GRAAL_TEST_POSTGRES_USER} and {@code GRAAL_TEST_POSTGRES_PASSWORD} are set
     * (environment or system properties of the same name in dotted lowercase), an EXTERNAL database —
     * for a CI without Docker, with a PostgreSQL service. <strong>A throwaway database
     * only</strong>: these tests run the migrations there and write tenants into it.
     */
    record Database(String jdbcUrl, String r2dbcUrl, String username, String password) {

        static java.util.Optional<Database> external() {
            String url = setting("GRAAL_TEST_POSTGRES_URL");
            if (url == null || url.isBlank()) {
                return java.util.Optional.empty();
            }
            String r2dbc = url.replaceFirst("^jdbc:", "r2dbc:") + (url.contains("?") ? "&" : "?") + "sslMode=disable";
            // Empty password allowed: a PostgreSQL service in "trust" on 127.0.0.1 (the
            // sidecar of the Tekton Task graal-maven-verify) does not ask for one, and git carries none.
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
     * Runs the nine migrations on the database, through {@link GraalMigrations} — the class the
     * application uses, with the seed context {@code graal}. Idempotent: on an already
     * migrated database (by a full context started before), Liquibase only verifies.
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
            throw new IllegalStateException("migrations of the test database", e);
        }
        migrated = true;
    }

    /** Two throwaway tenants, each with its realm: those of the cross-access cases. */
    public static final String TENANT_A = "c7-tenant-a";

    /** An identity of tenant A, without assignment: the rotation route must refuse it to whoever lacks IDENTITY_EDIT. */
    public static final String IDENTITY_A = "c7-identity-a";
    public static final String TENANT_B = "c7-tenant-b";
    public static final String REALM_A = "c7-realm-a";
    public static final String REALM_B = "c7-realm-b";

    /** The platform tenant of the Liquibase seed, the one of the {@link #platformAdminToken()} token. */
    public static final String ADMIN_TENANT = "graal-admin";
    public static final String ADMIN_PROJECT = "c7-project-admin";
    public static final String ADMIN_INFRASTRUCTURE = "c7-infra";

    private static boolean seeded;

    /**
     * Two tenants, an administrator user for each ({@code sub-a}, {@code sub-b}), a
     * user of A WITHOUT any assignment ({@code sub-c}), one project each; and, in the
     * platform tenant {@value #ADMIN_TENANT}, a project and a private infrastructure. Written in SQL, not
     * through the API: creating a tenant through the API creates a Keycloak realm, which these tests do not have.
     * On a migrated database ({@link #migrate()} or a full context already started), only once
     * per JVM; idempotent on a database that already has it ({@code on conflict do nothing}).
     */
    public static synchronized void seedTwoTenants() {
        if (seeded) {
            return;
        }
        sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT_A + "', 'standard', 'Tenant A', '" + REALM_A + "', 'free', 'a@graal.test', 'A', '{}', timestamp '2020-01-01', now()), "
                        + "('" + TENANT_B + "', 'standard', 'Tenant B', '" + REALM_B + "', 'free', 'b@graal.test', 'B', '{}', timestamp '2020-01-01', now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-a', '" + TENANT_A + "', 'sub-a', 'alice', '***************', 'alice@graal.test', false, now(), now()), "
                        + "('c7-user-b', '" + TENANT_B + "', 'sub-b', 'bob', '***************', 'bob@graal.test', false, now(), now()), "
                        // Carole: user of tenant A, WITHOUT any assignment.
                        + "('c7-user-c', '" + TENANT_A + "', 'sub-c', 'carole', '***************', 'carole@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                // Tenant Administrator (CommonRoles.TENANT_ADMINISTRATOR) of THEIR tenant, and of it alone.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-a', '" + TENANT_A + "', '0000-0000-0000-0001', 'c7-user-a', 'user', '" + TENANT_A + "', 'tenant', now(), now()), "
                        + "('c7-ra-b', '" + TENANT_B + "', '0000-0000-0000-0001', 'c7-user-b', 'user', '" + TENANT_B + "', 'tenant', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('c7-project-a', '" + TENANT_A + "', 'Project A', 'the project of tenant A', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                        + "('c7-project-b', '" + TENANT_B + "', 'Project B', 'the project of tenant B', 'user', now(), now(), false, false, '#0b0b0b', 'c7-user-b'), "
                        // The project of the PLATFORM tenant: the one the flag matrix
                        // queries with the platform-admin token (banner, project storage).
                        + "('" + ADMIN_PROJECT + "', '" + ADMIN_TENANT + "', 'Platform project', 'the project of graal-admin', 'user', now(), now(), false, false, '#0c0c0c', 'c7-admin') "
                        + "on conflict do nothing",
                // A PRIVATE infrastructure of graal-admin: the matrix reads capacity there
                // (baremetal-k8s) and the public IPs (public-ips). None is seeded by Liquibase.
                // "admin" target, NOT "kubernetes": the RunEventWatcher watches every
                // Kubernetes infrastructure, and a client without kubeconfig would read the workstation's —
                // a real cluster. An admin target is watched by nobody.
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + ADMIN_INFRASTRUCTURE + "', '" + ADMIN_TENANT + "', 'private', 'eu-west-3', 'FR', 'C7 infrastructure', "
                        + "'the one of the flag matrix', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false) "
                        + "on conflict do nothing",
                // An IDENTITY of tenant A: target of the rotation route (rotateIdentitySecret).
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + IDENTITY_A + "', '" + TENANT_A + "', 'internal', 'runner A', 'test identity', "
                        + "'initial-test-secret', now(), now(), '{}', '{}', false) "
                        + "on conflict do nothing");
        seeded = true;
    }

    /** Number of JWKS downloads: proof that the signature is checked through the real path. */
    public static int jwksCalls() {
        return JWKS_CALLS.get();
    }

    /** Executes SQL on the context database (test data: tenants, users, roles). */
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

    /** A JDBC connection to the context database, which the caller keeps open (to hold a lock, for example). */
    public static Connection connection() throws SQLException {
        start();
        return DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
    }

    /** Reads a text value (first column, first row) on the context database. */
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

    /** A console USER token ({@code azp} = {@value #UI_CLIENT}) in {@code realm}. */
    public static String userToken(String realm, String subject) {
        return token(realm, subject, UI_CLIENT, Map.of());
    }

    /** A MACHINE token ({@code client_credentials}): neither {@code user}, nor the console's {@code azp}. */
    public static String clientToken(String realm, String clientId) {
        return token(realm, "service-account-" + clientId, clientId, Map.of());
    }

    /**
     * The machine token of the PLATFORM realm ({@code admin}) carrying the realm role
     * {@code platform-admin}: the only client token that keeps a blank check
     * ({@code AbstractRbacService#isInternalPlatformToken}). To be presented with
     * {@code X-Tenant: graal-admin}, the platform tenant of the seed.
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
            throw new IllegalStateException("signing of the test token", e);
        }
    }
}
