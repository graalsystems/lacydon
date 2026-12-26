package graal.systems.system.blob.azure;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.azure.core.http.HttpClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.common.StorageSharedKeyCredential;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.AzureUri;
import graal.systems.system.Bucket;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An Azure bucket against Azurite, Microsoft's official emulator (2026-10-27): the complete journey
 * ({@link AzureBucketScenario}) with the account key, the REAL name of the blobs under the bucket's base, and the
 * service's refusals (wrong key, absent container) as explicit 400s.
 *
 * <p>The Azurite account is declared through {@code AZURITE_ACCOUNTS} with a key DRAWN on each run:
 * no key, not even an emulator's, is written in the repository.</p>
 *
 * <p>Docker required: without a daemon (CI with a PostgreSQL sidecar), the class is SKIPPED and says so
 * ({@code disabledWithoutDocker}); if the image does not start (workstation without access to Microsoft's
 * registry), it is aborted with the reason. Image:
 * {@code crane pull mcr.microsoft.com/azure-storage/azurite:3.35.0 a.tar && docker load -i a.tar}.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class AzureBucketStorageAdapterAzuriteTest {

    private static final String IMAGE = "mcr.microsoft.com/azure-storage/azurite:3.35.0";
    private static final String ACCOUNT = "graaltest";
    private static final String KEY = randomKey();
    private static final String CONTAINER = "graal-test";
    private static final Tenant TENANT = tenant();

    private static GenericContainer<?> azurite;
    private static String endpointTemplate;
    private static BlobContainerClient direct;

    @BeforeAll
    static void start() {
        azurite = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withEnv("AZURITE_ACCOUNTS", ACCOUNT + ":" + KEY)
                .withCommand("azurite-blob", "--blobHost", "0.0.0.0", "--blobPort", "10000", "--skipApiVersionCheck", "--loose")
                .withExposedPorts(10000)
                .waitingFor(Wait.forListeningPort());
        try {
            azurite.start();
        } catch (RuntimeException e) {
            Assumptions.abort("Azurite (" + IMAGE + ") does not start on this workstation: " + e.getMessage());
        }
        endpointTemplate = "http://" + azurite.getHost() + ":" + azurite.getMappedPort(10000) + "/%s";
        direct = new BlobServiceClientBuilder()
                .endpoint(endpointTemplate.replace("%s", ACCOUNT))
                .credential(new StorageSharedKeyCredential(ACCOUNT, KEY))
                .buildClient()
                .getBlobContainerClient(CONTAINER);
        direct.create();
    }

    @AfterAll
    static void stop() {
        if (azurite != null) {
            azurite.stop();
        }
    }

    @Test
    @DisplayName("full journey with the account key, under a base: list, upload, download, delete")
    void scenarioWithAccountKey() throws Exception {
        AzureBucketStorageAdapter adapter = adapter(Map.of("secret-key", KEY));
        AzureBucketScenario.run(adapter, TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER + "/base", "secret-key"));
    }

    @Test
    @DisplayName("the blobs live under the bucket base, and a bucket without a base serves the container root")
    void blobsLiveUnderTheBase() {
        AzureBucketStorageAdapter adapter = adapter(Map.of("secret-key", KEY));
        Bucket based = bucket("abfss://" + CONTAINER + "@" + ACCOUNT + ".dfs.core.windows.net/team-a", "secret-key");
        adapter.uploadFile(TENANT, based, "2026/", Flux.just(AzureBucketScenario.blob("a.csv", "text/csv", AzureBucketScenario.CSV))).block();
        assertThat(direct.listBlobs().stream().map(BlobItem::getName)).contains("team-a/2026/a.csv");

        Bucket root = bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "secret-key");
        assertThat(adapter.getChildren(TENANT, root, "/").collectList().block()).extracting(graal.systems.system.File::getName).contains("team-a/");
        assertThat(adapter.getChildren(TENANT, root, "team-a/2026").collectList().block()).extracting(graal.systems.system.File::getPath)
                .containsExactly("team-a/2026/a.csv");

        adapter.deleteFiles(TENANT, based, List.of("2026/a.csv")).block();
        assertThat(direct.listBlobs().stream().map(BlobItem::getName)).doesNotContain("team-a/2026/a.csv");
    }

    @Test
    @DisplayName("service refusals: wrong key, absent container → 400 BUCKET_STORAGE_REFUSED; unreadable key → 400 BUCKET_INVALID")
    void serviceRefusalsAreNamed() {
        String otherKey = randomKey();
        AzureBucketStorageAdapter adapter = adapter(Map.of("bad-key", otherKey, "key-unreadable", "not a key", "secret-key", KEY));

        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "bad-key"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_STORAGE_REFUSED").hasMessageNotContaining(otherKey);
        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/container-absent", "secret-key"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_STORAGE_REFUSED").hasMessageContaining("ContainerNotFound");
        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "key-unreadable"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_INVALID");
        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "secret-unknown"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_INVALID");
    }

    @Test
    @DisplayName("the sensor listing follows the pages past 1,000 blobs, up to the limit")
    void listObjectsReadsEveryPage() {
        Flux.range(0, 1005)
                .flatMap(i -> Mono.fromRunnable(() -> direct.getBlobClient("many/%05d".formatted(i))
                        .upload(com.azure.core.util.BinaryData.fromString("x"), true))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()), 16)
                .then().block();
        AzureBucketStorageAdapter adapter = adapter(Map.of("secret-key", KEY));
        Bucket root = bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "secret-key");

        assertThat(adapter.listObjects(TENANT, root, "many/", 100_000).collectList().block()).hasSize(1005);
        assertThat(adapter.listObjects(TENANT, root, "many/", 1002).collectList().block()).hasSize(1002);
    }

    @Test
    @DisplayName("a storage that never answers ends the sensor listing with a refusal")
    void aSilentStorageEndsTheListing() {
        SecretManagerInputPort port = mock(SecretManagerInputPort.class);
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(KEY.getBytes(StandardCharsets.UTF_8)));
        when(port.findSecretById(any(), any())).thenReturn(Mono.just(secret));
        AzureBucketStorageAdapter adapter = new AzureBucketStorageAdapter(port, request -> Mono.never(), Clock.systemUTC());
        adapter.setListTimeout(java.time.Duration.ofSeconds(1));

        assertThatThrownBy(() -> adapter.listObjects(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "secret-key"), "", 10)
                .collectList().block(java.time.Duration.ofSeconds(20)))
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_STORAGE_REFUSED");
    }

    private static AzureBucketStorageAdapter adapter(Map<String, String> secrets) {
        SecretManagerInputPort port = mock(SecretManagerInputPort.class);
        when(port.findSecretById(any(), any())).thenReturn(Mono.empty());
        secrets.forEach((id, value) -> {
            Secret secret = new Secret();
            secret.setId(id);
            secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
            when(port.findSecretById(any(), eq(id))).thenReturn(Mono.just(secret));
        });
        AzureBucketStorageAdapter adapter = new AzureBucketStorageAdapter(port, HttpClient.createDefault(), Clock.systemUTC());
        adapter.setBlobEndpoint(endpointTemplate);
        return adapter;
    }

    private static Bucket bucket(String path, String accountKeySecretId) {
        AzureUri uri = new AzureUri();
        uri.setPath(path);
        uri.setAccountKey(accountKeySecretId);
        Bucket bucket = new Bucket();
        bucket.setId("bucket-azure");
        bucket.setUri(uri);
        return bucket;
    }

    private static String randomKey() {
        byte[] bytes = new byte[64];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }
}
