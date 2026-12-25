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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What ADR 0136 relies on from Polaris, on the REAL one (1.8.0, with the STS of MinIO): the credentials vended for one
 * table open neither the files of another nor the listing of their names, and no table can be declared over the directory
 * of another, at creation or afterwards.
 *
 * <p>To run: a Docker daemon; the images {@code apache/polaris:1.8.0} (another one: {@code GRAAL_TEST_POLARIS_IMAGE}) and
 * the MinIO of {@code CountingMinio}; {@code GRAAL_TEST_POLARIS=1}, as it is heavy. Skipped otherwise.</p>
 */
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_POLARIS", matches = "1")
class PolarisCredentialsScopeLiveTest {

    private static final String IMAGE = System.getenv().getOrDefault("GRAAL_TEST_POLARIS_IMAGE", "apache/polaris:1.8.0");
    private static final String ROOT_SECRET = "polaris-root-live-test";
    private static final String TABLES = "/api/catalog/v1/graal/namespaces/t_a/tables";
    private static final String SCHEMA = "{\"type\":\"struct\",\"fields\":[{\"id\":1,\"name\":\"k\",\"required\":false,\"type\":\"long\"}]}";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();
    private String polarisUrl;
    private String token;

    @Test
    @DisplayName("credentials of one table open nothing of another, and no table can be declared over it")
    @SuppressWarnings("resource")
    void vendedCredentialsStayInTheirTable() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no Docker daemon");
        try (Network network = Network.newNetwork();
             GenericContainer<?> minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                     .withNetwork(network).withNetworkAliases("minio")
                     .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                     .withCommand("server", "/data").withExposedPorts(9000)
                     .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(3)));
             GenericContainer<?> polaris = new GenericContainer<>(DockerImageName.parse(IMAGE))
                     .withNetwork(network)
                     .withEnv(Map.of("POLARIS_BOOTSTRAP_CREDENTIALS", "POLARIS,root," + ROOT_SECRET,
                             "AWS_ACCESS_KEY_ID", CountingMinio.ACCESS_KEY, "AWS_SECRET_ACCESS_KEY", CountingMinio.SECRET_KEY,
                             "AWS_REGION", "us-east-1"))
                     .withExposedPorts(8181, 8182)
                     .waitingFor(Wait.forHttp("/q/health/ready").forPort(8182).withStartupTimeout(Duration.ofMinutes(5)))) {
            minio.start();
            polaris.start();
            String host = "localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost();
            String s3 = "http://" + host + ":" + minio.getMappedPort(9000);
            this.polarisUrl = "http://" + host + ":" + polaris.getMappedPort(8181);
            S3Client root = s3(s3, StaticCredentialsProvider.create(AwsBasicCredentials.create(CountingMinio.ACCESS_KEY,
                    CountingMinio.SECRET_KEY)));
            root.createBucket(r -> r.bucket("lake"));
            signIn();
            createCatalog(s3);

            JsonNode secret = table("{\"name\":\"secret\",\"schema\":" + SCHEMA + "}");
            JsonNode open = table("{\"name\":\"open\",\"schema\":" + SCHEMA + "}");
            String directory = secret.path("metadata").path("location").asString("");
            assertThat(directory).isEqualTo("s3://lake/t_a/secret");
            root.putObject(r -> r.bucket("lake").key("t_a/secret/data/x.parquet"), RequestBody.fromString("salaries"));
            root.putObject(r -> r.bucket("lake").key("t_a/open/data/y.parquet"), RequestBody.fromString("weather"));

            JsonNode config = open.path("config");
            S3Client vended = s3(s3, StaticCredentialsProvider.create(AwsSessionCredentials.create(
                    config.path("s3.access-key-id").asString(""), config.path("s3.secret-access-key").asString(""),
                    config.path("s3.session-token").asString(""))));
            assertThat(vended.getObjectAsBytes(r -> r.bucket("lake").key("t_a/open/data/y.parquet")).asUtf8String())
                    .isEqualTo("weather");
            refused(() -> vended.getObjectAsBytes(r -> r.bucket("lake").key("t_a/secret/data/x.parquet")));
            refused(() -> vended.putObject(r -> r.bucket("lake").key("t_a/secret/data/z"), RequestBody.fromString("z")));
            refused(() -> vended.listObjectsV2(r -> r.bucket("lake").prefix("t_a/secret/")));
            refused(() -> vended.listObjectsV2(r -> r.bucket("lake").prefix("t_a/")));

            // Declaring a table over, under or around the directory of another, at creation…
            for (String elsewhere : new String[]{directory, directory + "/inner", "s3://lake/t_a"}) {
                for (String body : new String[]{
                        "\"location\":\"" + elsewhere + "\"",
                        "\"location\":\"" + elsewhere + "\",\"stage-create\":true",
                        "\"properties\":{\"write.data.path\":\"" + elsewhere + "\"}",
                        "\"properties\":{\"write.metadata.path\":\"" + elsewhere + "\"}"}) {
                    assertThat(post(TABLES, "{\"name\":\"other\",\"schema\":" + SCHEMA + "," + body + "}").statusCode())
                            .as(body).isEqualTo(403);
                }
            }
            // … by registering its metadata, and by moving a table afterwards.
            assertThat(post("/api/catalog/v1/graal/namespaces/t_a/register",
                    "{\"name\":\"other\",\"metadata-location\":\"" + secret.path("metadata-location").asString("") + "\"}").statusCode())
                    .isEqualTo(403);
            for (String update : new String[]{
                    "{\"action\":\"set-location\",\"location\":\"" + directory + "\"}",
                    "{\"action\":\"set-properties\",\"updates\":{\"write.data.path\":\"" + directory + "/data\"}}",
                    "{\"action\":\"set-properties\",\"updates\":{\"write.metadata.path\":\"" + directory + "/metadata\"}}",
                    "{\"action\":\"set-properties\",\"updates\":{\"write.data.path\":\"s3://lake/t_a\"}}"}) {
                assertThat(post(TABLES + "/open", "{\"requirements\":[],\"updates\":[" + update + "]}").statusCode())
                        .as(update).isEqualTo(403);
            }
        }
    }

    private static void refused(Runnable read) {
        assertThatThrownBy(read::run).isInstanceOfSatisfying(S3Exception.class, e -> assertThat(e.statusCode()).isEqualTo(403));
    }

    private static S3Client s3(String endpoint, StaticCredentialsProvider credentials) {
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1).credentialsProvider(credentials)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
    }

    private void signIn() throws Exception {
        String form = "grant_type=client_credentials&client_id=root&client_secret=" + URLEncoder.encode(ROOT_SECRET, StandardCharsets.UTF_8)
                + "&scope=PRINCIPAL_ROLE:ALL";
        HttpResponse<String> r = this.http.send(HttpRequest.newBuilder(URI.create(this.polarisUrl + "/api/catalog/v1/oauth/tokens"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
        this.token = JSON.readTree(r.body()).path("access_token").asString("");
        assertThat(this.token).as(r.body()).isNotBlank();
    }

    private void createCatalog(String s3) throws Exception {
        String body = """
                {"catalog": {"type": "INTERNAL", "name": "graal",
                  "properties": {"default-base-location": "s3://lake/"},
                  "storageConfigInfo": {"storageType": "S3", "allowedLocations": ["s3://lake/"], "endpoint": "%s",
                    "endpointInternal": "http://minio:9000", "stsEndpoint": "http://minio:9000", "pathStyleAccess": true,
                    "region": "us-east-1", "roleArn": "arn:aws:iam:::role/r", "kmsUnavailable": true}}}""".formatted(s3);
        HttpResponse<String> r = post("/api/management/v1/catalogs", body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        r = send("PUT", "/api/management/v1/catalogs/graal/catalog-roles/catalog_admin/grants",
                "{\"grant\": {\"type\": \"catalog\", \"privilege\": \"CATALOG_MANAGE_CONTENT\"}}");
        assertThat(r.statusCode()).as(r.body()).isBetween(200, 204);
        r = post("/api/catalog/v1/graal/namespaces", "{\"namespace\":[\"t_a\"]}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }

    private JsonNode table(String body) throws Exception {
        HttpResponse<String> r = post(TABLES, body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return JSON.readTree(r.body());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return send("POST", path, body);
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return this.http.send(HttpRequest.newBuilder(URI.create(this.polarisUrl + path)).timeout(Duration.ofMinutes(5))
                        .header("Authorization", "Bearer " + this.token).header("Content-Type", "application/json")
                        .header("X-Iceberg-Access-Delegation", "vended-credentials")
                        .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
