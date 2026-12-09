package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0101 contre un VRAI Ceph RGW — JAMAIS le RGW partagé de {@code data} : un RGW 20.2.4 JETABLE en conteneur, STS
 * actif, un rôle {@code graal-run} en qui seul l'utilisateur {@code graal-sts} a confiance, deux utilisateurs
 * {@code t1}, {@code t2} propriétaires de {@code t1-libraries}, {@code t2-libraries} (commandes dans l'ADR 0101,
 * § « Mesures »). Sauté sans {@code GRAAL_TEST_RGW_STS_ENDPOINT}.
 *
 * <p>Variables : {@code GRAAL_TEST_RGW_STS_ENDPOINT}, {@code GRAAL_TEST_RGW_STS_ROLE_ARN},
 * {@code GRAAL_TEST_RGW_STS_ACCESS_KEY}/{@code _SECRET_KEY} (graal-sts), {@code GRAAL_TEST_RGW_T1_ACCESS_KEY}/{@code _SECRET_KEY},
 * {@code GRAAL_TEST_RGW_T2_ACCESS_KEY}/{@code _SECRET_KEY}.</p>
 */
class RunStorageCredentialsRgwLiveTest {

    private static String env(String name) {
        return System.getenv(name);
    }

    private static S3Client s3(String endpoint, AwsCredentials c) {
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(c))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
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
    @DisplayName("RGW réel : portée seule, un appel pour N runs identiques, plafond tenu, ARN dangereuse refusée AVANT le RGW (qui reste vivant)")
    void againstARealRgw() throws Exception {
        String endpoint = env("GRAAL_TEST_RGW_STS_ENDPOINT");
        Assumptions.assumeTrue(endpoint != null && !endpoint.isBlank(), "GRAAL_TEST_RGW_STS_ENDPOINT absent : pas de RGW de test");
        for (String[] t : List.of(new String[]{"T1", "t1-libraries"}, new String[]{"T2", "t2-libraries"})) {
            S3Client owner = s3(endpoint, AwsBasicCredentials.create(env("GRAAL_TEST_RGW_" + t[0] + "_ACCESS_KEY"), env("GRAAL_TEST_RGW_" + t[0] + "_SECRET_KEY")));
            status(() -> owner.createBucket(r -> r.bucket(t[1])));
            owner.putObject(r -> r.bucket(t[1]).key("p/lib.jar"), RequestBody.fromString("jar"));
            owner.putObject(r -> r.bucket(t[1]).key("p/other.jar"), RequestBody.fromString("other"));
        }
        StsSettings settings = new StsSettings(true, false, endpoint, "us-east-1", env("GRAAL_TEST_RGW_STS_ROLE_ARN"),
                env("GRAAL_TEST_RGW_STS_ACCESS_KEY"), env("GRAAL_TEST_RGW_STS_SECRET_KEY"), 2, 20, Duration.ofSeconds(20),
                Duration.ofHours(1), Duration.ofMinutes(5), 1, Duration.ofMillis(100), 5, Duration.ofSeconds(30), 100);
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        AwsSdkStsCaller real = new AwsSdkStsCaller(settings);
        RunStorageCredentials broker = new RunStorageCredentials(settings, (n, p, d) -> {
            calls.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                return real.assumeRole(n, p, d);
            } finally {
                inFlight.decrementAndGet();
            }
        }, null, Clock.systemUTC());

        TemporaryCredentials c = broker.credentials("t1", RunStorageScope.of(endpoint,
                List.of(RunStorageScope.Grant.readObject("t1-libraries", "p/lib.jar"))), Duration.ofMinutes(10)).block(Duration.ofSeconds(30));
        S3Client run = s3(endpoint, AwsSessionCredentials.create(c.accessKeyId(), c.secretAccessKey(), c.sessionToken()));
        Map<String, Integer> got = new LinkedHashMap<>();
        got.put("GET t1-libraries/p/lib.jar", status(() -> run.getObjectAsBytes(r -> r.bucket("t1-libraries").key("p/lib.jar"))));
        got.put("GET t1-libraries/p/other.jar", status(() -> run.getObjectAsBytes(r -> r.bucket("t1-libraries").key("p/other.jar"))));
        got.put("GET t2-libraries/p/lib.jar", status(() -> run.getObjectAsBytes(r -> r.bucket("t2-libraries").key("p/lib.jar"))));
        got.put("PUT t1-libraries/p/x", status(() -> run.putObject(r -> r.bucket("t1-libraries").key("p/x"), RequestBody.fromString("x"))));
        got.put("LIST t1-libraries", status(() -> run.listObjectsV2(r -> r.bucket("t1-libraries"))));
        assertThat(got).containsExactly(Map.entry("GET t1-libraries/p/lib.jar", 200), Map.entry("GET t1-libraries/p/other.jar", 403),
                Map.entry("GET t2-libraries/p/lib.jar", 403), Map.entry("PUT t1-libraries/p/x", 403), Map.entry("LIST t1-libraries", 403));

        calls.set(0);
        List<TemporaryCredentials> burst = Flux.range(0, 30)
                .flatMap(i -> broker.credentials("t1", RunStorageScope.of(endpoint,
                        List.of(RunStorageScope.Grant.readObject("t1-libraries", "burst/" + (i % 3) + ".jar"))), Duration.ofMinutes(5)), 30)
                .collectList().block(Duration.ofSeconds(60));
        assertThat(burst).hasSize(30);
        assertThat(calls.get()).as("30 runs, 3 portées").isEqualTo(3);
        assertThat(maxInFlight.get()).isLessThanOrEqualTo(2);

        calls.set(0);
        assertThatThrownBy(() -> broker.credentials("t1", RunStorageScope.of(endpoint,
                List.of(RunStorageScope.Grant.readObject("t1-libraries", "a".repeat(1024)))), Duration.ofMinutes(1)).block())
                .as("clé de 1024 octets : refusée à la construction de la portée").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunStorageScope.Grant.readObject("t1-libraries", "€".repeat(340)))
                .as("clé multi-octet (1020 octets en 340 caractères)").isInstanceOf(IllegalArgumentException.class);
        assertThat(calls.get()).as("aucune requête n'est partie").isZero();
        HttpResponse<Void> alive = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(endpoint + "/")).build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(alive.statusCode()).as("le RGW répond toujours").isEqualTo(200);
    }
}
