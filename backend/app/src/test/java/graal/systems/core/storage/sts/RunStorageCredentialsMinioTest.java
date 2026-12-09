package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.CountingMinio;
import io.minio.admin.MinioAdminClient;
import io.minio.admin.UserInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Flux;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0101 contre un VRAI MinIO (Testcontainers, image épinglée de {@link CountingMinio}) — le stockage de k3d et de
 * l'installation autonome : {@code AssumeRole} par le code de production ({@link AwsSdkStsCaller} derrière
 * {@link RunStorageCredentials}), droits = utilisateur {@code graal-sts} ∩ politique de session.
 */
// Sans Docker (CI Tekton du build), la classe est sautée, comme les autres tests Testcontainers.
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class RunStorageCredentialsMinioTest {

    private static final String STS_USER = "graal-sts";
    private static final String STS_SECRET = "graal-sts-test-secret";
    private static GenericContainer<?> minio;
    private static String endpoint;
    private static S3Client root;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() throws Exception {
        minio = new GenericContainer<>(DockerImageName.parse(CountingMinio.IMAGE))
                .withEnv(Map.of("MINIO_ROOT_USER", CountingMinio.ACCESS_KEY, "MINIO_ROOT_PASSWORD", CountingMinio.SECRET_KEY))
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        minio.start();
        String host = "localhost".equals(minio.getHost()) ? "127.0.0.1" : minio.getHost();
        endpoint = "http://" + host + ":" + minio.getMappedPort(9000);
        root = s3(AwsBasicCredentials.create(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY));
        for (String b : List.of("t1-libraries", "t2-libraries")) {
            root.createBucket(r -> r.bucket(b));
            root.putObject(r -> r.bucket(b).key("p/lib.jar"), RequestBody.fromString("jar of " + b));
            root.putObject(r -> r.bucket(b).key("p/other.jar"), RequestBody.fromString("other"));
        }
        // L'appelant du STS : comme le rôle de la plateforme sur RGW, borné aux buckets des locataires.
        MinioAdminClient admin = MinioAdminClient.builder().endpoint(endpoint)
                .credentials(CountingMinio.ACCESS_KEY, CountingMinio.SECRET_KEY).build();
        admin.addCannedPolicy("graal-run", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket","s3:PutObject"],
                 "Resource":["arn:aws:s3:::*-libraries","arn:aws:s3:::*-libraries/*","arn:aws:s3:::*-datalake","arn:aws:s3:::*-datalake/*"]}]}""");
        admin.addUser(STS_USER, UserInfo.Status.ENABLED, STS_SECRET, "graal-run", null);
        admin.setPolicy(STS_USER, false, "graal-run");
    }

    @AfterAll
    static void stop() {
        if (minio != null) {
            minio.stop();
        }
    }

    private static S3Client s3(software.amazon.awssdk.auth.credentials.AwsCredentials c) {
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(c))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
    }

    private static StsSettings settings(int maxConcurrent) {
        return new StsSettings(true, false, endpoint, "us-east-1", "", STS_USER, STS_SECRET, maxConcurrent, 50,
                Duration.ofSeconds(20), Duration.ofHours(1), Duration.ofMinutes(5), 1, Duration.ofMillis(100), 5,
                Duration.ofSeconds(30), 100);
    }

    private static int status(Runnable r) {
        try {
            r.run();
            return 200;
        } catch (S3Exception e) {
            return e.statusCode();
        }
    }

    @Test
    @DisplayName("MinIO réel : le run lit SON objet ; autre objet, autre locataire, écriture, liste : refusés")
    void aRunGetsOnlyItsScope() {
        RunStorageCredentials broker = new RunStorageCredentials(settings(4), new AwsSdkStsCaller(settings(4)), null, Clock.systemUTC());
        TemporaryCredentials c = broker.credentials("t1", RunStorageScope.of(endpoint,
                List.of(RunStorageScope.Grant.readObject("t1-libraries", "p/lib.jar"))), Duration.ofMinutes(10)).block(Duration.ofSeconds(30));
        assertThat(c.sessionToken()).isNotBlank();
        S3Client run = s3(AwsSessionCredentials.create(c.accessKeyId(), c.secretAccessKey(), c.sessionToken()));
        Map<String, Integer> got = new LinkedHashMap<>();
        got.put("GET t1-libraries/p/lib.jar", status(() -> run.getObjectAsBytes(r -> r.bucket("t1-libraries").key("p/lib.jar"))));
        got.put("GET t1-libraries/p/other.jar", status(() -> run.getObjectAsBytes(r -> r.bucket("t1-libraries").key("p/other.jar"))));
        got.put("GET t2-libraries/p/lib.jar", status(() -> run.getObjectAsBytes(r -> r.bucket("t2-libraries").key("p/lib.jar"))));
        got.put("PUT t1-libraries/p/x", status(() -> run.putObject(r -> r.bucket("t1-libraries").key("p/x"), RequestBody.fromString("x"))));
        got.put("LIST t1-libraries", status(() -> run.listObjectsV2(r -> r.bucket("t1-libraries"))));
        assertThat(got).containsExactly(
                Map.entry("GET t1-libraries/p/lib.jar", 200),
                Map.entry("GET t1-libraries/p/other.jar", 403),
                Map.entry("GET t2-libraries/p/lib.jar", 403),
                Map.entry("PUT t1-libraries/p/x", 403),
                Map.entry("LIST t1-libraries", 403));
    }

    @Test
    @DisplayName("MinIO réel : 16 runs simultanés, 4 portées → 4 AssumeRole ; 8 portées distinctes, plafond 2 → jamais plus de 2 à la fois")
    void concurrentRunsAreBounded() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        AwsSdkStsCaller real = new AwsSdkStsCaller(settings(2));
        StsCaller counting = (name, policy, seconds) -> {
            calls.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(100);
                return real.assumeRole(name, policy, seconds);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                inFlight.decrementAndGet();
            }
        };
        RunStorageCredentials broker = new RunStorageCredentials(settings(2), counting, null, Clock.systemUTC());
        List<TemporaryCredentials> shared = Flux.range(0, 16)
                .flatMap(i -> broker.credentials("t1", RunStorageScope.of(endpoint,
                        List.of(RunStorageScope.Grant.readObject("t1-libraries", "p/lib-" + (i % 4) + ".jar"))), Duration.ofMinutes(5)), 16)
                .collectList().block(Duration.ofSeconds(60));
        assertThat(shared).hasSize(16);
        assertThat(calls.get()).as("16 runs, 4 portées").isEqualTo(4);

        calls.set(0);
        List<TemporaryCredentials> distinct = Flux.range(0, 8)
                .flatMap(i -> broker.credentials("t1", RunStorageScope.of(endpoint,
                        List.of(RunStorageScope.Grant.readObject("t1-libraries", "q/" + i + ".jar"))), Duration.ofMinutes(5)), 8)
                .collectList().block(Duration.ofSeconds(60));
        assertThat(distinct).hasSize(8).allMatch(c -> !c.sessionToken().isBlank());
        assertThat(calls.get()).as("≤ N appels pour N runs").isEqualTo(8);
        assertThat(maxInFlight.get()).as("plafond de concurrence").isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("MinIO réel : la clé PERMANENTE d'un autre utilisateur ne fait pas d'AssumeRole sur ces droits (refus DENIED, pas de reprise)")
    void wrongCallerIsDenied() {
        StsSettings bad = new StsSettings(true, false, endpoint, "us-east-1", "", "nobody", "nobody-secret", 2, 50,
                Duration.ofSeconds(5), Duration.ofHours(1), Duration.ofMinutes(5), 2, Duration.ofMillis(50), 5, Duration.ofSeconds(30), 10);
        AtomicInteger calls = new AtomicInteger();
        AwsSdkStsCaller real = new AwsSdkStsCaller(bad);
        RunStorageCredentials broker = new RunStorageCredentials(bad, (n, p, d) -> {
            calls.incrementAndGet();
            return real.assumeRole(n, p, d);
        }, null, Clock.systemUTC());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> broker.credentials("t1", RunStorageScope.of(endpoint,
                        List.of(RunStorageScope.Grant.readObject("t1-libraries", "p/lib.jar"))), Duration.ofMinutes(1)).block(Duration.ofSeconds(30)))
                .hasMessageContaining("DENIED");
        assertThat(calls.get()).isEqualTo(1);
    }
}
