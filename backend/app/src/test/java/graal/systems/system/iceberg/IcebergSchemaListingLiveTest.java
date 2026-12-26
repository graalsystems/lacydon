package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.CountingMinio;
import graal.systems.core.Tenant;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * What a BI tool asks to list the schemas, answered by a real Trino 483 on a real Polaris 1.8.0 that trusts graal-api's
 * issuer, the engine under its own principal and through the relay (ADR 0113, follow-up 6): Polaris refuses that
 * principal the root of the catalog, and the relay names the schema of the tenant.
 *
 * <p>To run: a Docker daemon; the images {@code apache/polaris:1.8.0} (another one: {@code GRAAL_TEST_POLARIS_IMAGE}),
 * {@code trinodb/trino:483} and the MinIO of {@code CountingMinio}; {@code GRAAL_TEST_POLARIS=1}, as it is heavy. Skipped
 * otherwise.</p>
 */
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_POLARIS", matches = "1")
class IcebergSchemaListingLiveTest {

    private static final String IMAGE = System.getenv().getOrDefault("GRAAL_TEST_POLARIS_IMAGE", "apache/polaris:1.8.0");

    @Test
    @DisplayName("the engine of a tenant lists its own schema, and no other tenant's")
    @SuppressWarnings("resource")
    void theEngineListsItsSchema() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no Docker daemon");
        // graal-api's two doors to the catalog, the issuer and the relay, on the host: their port is known before they are.
        AtomicReference<HttpHandler> api = new AtomicReference<>();
        DisposableServer server = HttpServer.create().port(0).handle(new ReactorHttpHandlerAdapter(
                (request, response) -> api.get().handle(request, response))).bindNow();
        Testcontainers.exposeHostPorts(server.port());
        String base = "http://host.testcontainers.internal:" + server.port();
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of(base + "/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(30)).orElseThrow();
        try (Network network = Network.newNetwork();
             GenericContainer<?> minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                     .withNetwork(network).withNetworkAliases("minio")
                     .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                     .withCommand("server", "/data").withExposedPorts(9000)
                     .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(3)));
             GenericContainer<?> polaris = new GenericContainer<>(DockerImageName.parse(IMAGE))
                     .withNetwork(network)
                     .withEnv(Map.ofEntries(
                             Map.entry("POLARIS_BOOTSTRAP_CREDENTIALS", "POLARIS,root,never-used"),
                             Map.entry("AWS_ACCESS_KEY_ID", CountingMinio.ACCESS_KEY),
                             Map.entry("AWS_SECRET_ACCESS_KEY", CountingMinio.SECRET_KEY), Map.entry("AWS_REGION", "us-east-1"),
                             // As the chart does: external authentication only.
                             Map.entry("POLARIS_AUTHENTICATION_TYPE", "external"), Map.entry("QUARKUS_OIDC_TENANT_ENABLED", "true"),
                             Map.entry("QUARKUS_OIDC_AUTH_SERVER_URL", issuer.discovery().get("issuer").toString()),
                             Map.entry("QUARKUS_OIDC_CLIENT_ID", "polaris"), Map.entry("QUARKUS_OIDC_APPLICATION_TYPE", "service"),
                             Map.entry("QUARKUS_OIDC_TOKEN_AUDIENCE", "polaris"),
                             Map.entry("QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH", "roles"),
                             Map.entry("POLARIS_OIDC_PRINCIPAL_MAPPER_NAME_CLAIM_PATH", "sub")))
                     .withExposedPorts(8181, 8182)
                     .waitingFor(Wait.forHttp("/q/health/ready").forPort(8182).withStartupTimeout(Duration.ofMinutes(5)))) {
            minio.start();
            String host = "localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost();
            try (S3Client s3 = S3Client.builder().endpointOverride(URI.create("http://" + host + ":" + minio.getMappedPort(9000)))
                    .region(Region.US_EAST_1)
                    .credentialsProvider(StaticCredentialsProvider.create(
                            AwsBasicCredentials.create(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY)))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .httpClient(UrlConnectionHttpClient.create()).build()) {
                s3.createBucket(r -> r.bucket("lake"));
            }
            // The issuer must answer before Polaris asks it who signs.
            TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
            Mockito.when(tenants.findTenantById(anyString())).thenAnswer(i -> Mono.just(tenant(i.getArgument(0))));
            AtomicReference<PolarisCatalog> catalog = new AtomicReference<>();
            api.set(WebHttpHandlerBuilder.webHandler(exchange -> exchange.getResponse().setComplete())
                    .filter(new IcebergOidcEndpoints(catalog(issuer, "http://127.0.0.1:1", tenants), null, tenants, "")).build());
            polaris.start();
            String polarisUrl = "http://" + host + ":" + polaris.getMappedPort(8181);
            catalog.set(catalog(issuer, polarisUrl, tenants));
            api.set(WebHttpHandlerBuilder.webHandler(exchange -> exchange.getResponse().setComplete())
                    .filter(new IcebergOidcEndpoints(catalog.get(), null, tenants, ""), new IcebergPolarisRelay(catalog.get(), true))
                    .build());
            // Another tenant's namespace, which nothing of the first may show.
            catalog.get().ensureTenantNamespace(tenant("2")).block(Duration.ofMinutes(2));

            String engine = IcebergOidcIssuer.subjectOf("1", PolarisCatalog.enginePrincipalId("dwh-1"));
            String properties = """
                    connector.name=iceberg
                    iceberg.catalog.type=rest
                    iceberg.rest-catalog.uri=%1$s/iceberg/1/polaris
                    iceberg.rest-catalog.warehouse=graal
                    iceberg.rest-catalog.security=OAUTH2
                    iceberg.rest-catalog.oauth2.credential=%2$s:%3$s
                    iceberg.rest-catalog.oauth2.server-uri=%1$s/iceberg/1/v1/oauth/tokens
                    iceberg.rest-catalog.oauth2.scope=%4$s
                    iceberg.rest-catalog.oauth2.token-exchange-enabled=false
                    iceberg.rest-catalog.vended-credentials-enabled=true
                    iceberg.rest-catalog.nested-namespace-enabled=true
                    iceberg.rest-catalog.view-endpoints-enabled=false
                    fs.s3.enabled=true
                    s3.endpoint=http://minio:9000
                    s3.region=us-east-1
                    s3.path-style-access=true
                    """.formatted(base, engine, issuer.engineSecret("1", "dwh-1", 0), IcebergOidcIssuer.SCOPE);
            try (GenericContainer<?> trino = new GenericContainer<>("trinodb/trino:483")
                    .withNetwork(network).withExposedPorts(8080)
                    .withCreateContainerCmdModifier(c -> c.getHostConfig().withMemory(2L << 30).withMemorySwap(2L << 30))
                    .withCopyToContainer(Transferable.of(properties.getBytes(StandardCharsets.UTF_8), 0444),
                            "/etc/trino/catalog/iceberg.properties")
                    .waitingFor(Wait.forLogMessage(".*SERVER STARTED.*", 1).withStartupTimeout(Duration.ofMinutes(10)))) {
                trino.start();
                Properties user = new Properties();
                user.setProperty("user", "bi");
                try (Connection c = DriverManager.getConnection(
                        "jdbc:trino://" + trino.getHost() + ":" + trino.getMappedPort(8080), user)) {
                    // `system` is the connector's own, empty here; the rules of an engine are not loaded in this test.
                    assertThat(rows(c, "SHOW SCHEMAS FROM iceberg")).containsExactlyInAnyOrder("information_schema", "system", "t_1");
                    try (Statement s = c.createStatement()) {
                        s.execute("CREATE TABLE iceberg.t_1.sales (region varchar)");
                    }
                    assertThat(rows(c, "SELECT schema_name FROM iceberg.information_schema.schemata"))
                            .containsExactlyInAnyOrder("information_schema", "system", "t_1");
                    assertThat(rows(c, "SELECT table_schema || '.' || table_name FROM iceberg.information_schema.tables "
                            + "WHERE table_schema NOT IN ('information_schema', 'system')")).containsExactly("t_1.sales");
                    assertThat(rows(c, "SELECT table_schem FROM system.jdbc.schemas WHERE table_catalog = 'iceberg'"))
                            .containsExactlyInAnyOrder("information_schema", "system", "t_1");
                }
            }
            // And Polaris itself still refuses the engine the root of the catalog: the answer above is the relay's.
            String token = issuer.mint(engine, engine, Map.of("graal_tenant", "1", "graal_engine", "dwh-1", "graal_gen", 0),
                    Instant.now());
            assertThat(HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(polarisUrl + "/api/catalog/v1/graal/namespaces"))
                    .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
        } finally {
            server.disposeNow();
        }
    }

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private static PolarisCatalog catalog(IcebergOidcIssuer issuer, String url, TenantManagerInputPort tenants) {
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, url, "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("lake", "", "http://minio:9000", "", "us-east-1", "arn:aws:iam:::role/r", "", "", ""),
                false, false);
        PolarisCatalog catalog = new PolarisCatalog(settings, issuer, new PolarisClient(settings, issuer), null, tenants, null);
        catalog.setEngineDirectory((t, dwh) -> Mono.just(0));
        return catalog;
    }

    private static List<String> rows(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            while (r.next()) {
                rows.add(r.getString(1));
            }
            return rows;
        }
    }
}
