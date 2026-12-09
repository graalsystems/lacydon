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
 * Un bucket Azure contre Azurite, l'émulateur officiel de Microsoft (2026-10-27) : le parcours complet
 * ({@link AzureBucketScenario}) par la clé du compte, le nom RÉEL des blobs sous la base du bucket, et les
 * refus du service (mauvaise clé, conteneur absent) en 400 nommés.
 *
 * <p>Le compte d'Azurite est déclaré par {@code AZURITE_ACCOUNTS} avec une clé TIRÉE à chaque exécution :
 * aucune clé, même d'émulateur, n'est écrite dans le dépôt.</p>
 *
 * <p>Docker requis : sans démon (CI à sidecar PostgreSQL), la classe est SAUTÉE et le dit
 * ({@code disabledWithoutDocker}) ; si l'image ne démarre pas (poste sans accès au registre de Microsoft),
 * elle est interrompue avec la raison. Image : {@code crane pull mcr.microsoft.com/azure-storage/azurite:3.35.0 a.tar && docker load -i a.tar}.</p>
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
            Assumptions.abort("Azurite (" + IMAGE + ") ne démarre pas sur ce poste : " + e.getMessage());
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
    @DisplayName("parcours complet par la clé du compte, sous une base : lister, déposer, télécharger, supprimer")
    void scenarioWithAccountKey() throws Exception {
        AzureBucketStorageAdapter adapter = adapter(Map.of("secret-cle", KEY));
        AzureBucketScenario.run(adapter, TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER + "/base", "secret-cle"));
    }

    @Test
    @DisplayName("les blobs vivent sous la base du bucket, et un bucket sans base sert la racine du conteneur")
    void blobsLiveUnderTheBase() {
        AzureBucketStorageAdapter adapter = adapter(Map.of("secret-cle", KEY));
        Bucket based = bucket("abfss://" + CONTAINER + "@" + ACCOUNT + ".dfs.core.windows.net/equipe-a", "secret-cle");
        adapter.uploadFile(TENANT, based, "2026/", Flux.just(AzureBucketScenario.blob("a.csv", "text/csv", AzureBucketScenario.CSV))).block();
        assertThat(direct.listBlobs().stream().map(BlobItem::getName)).contains("equipe-a/2026/a.csv");

        Bucket root = bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "secret-cle");
        assertThat(adapter.getChildren(TENANT, root, "/").collectList().block()).extracting(graal.systems.system.File::getName).contains("equipe-a/");
        assertThat(adapter.getChildren(TENANT, root, "equipe-a/2026").collectList().block()).extracting(graal.systems.system.File::getPath)
                .containsExactly("equipe-a/2026/a.csv");

        adapter.deleteFiles(TENANT, based, List.of("2026/a.csv")).block();
        assertThat(direct.listBlobs().stream().map(BlobItem::getName)).doesNotContain("equipe-a/2026/a.csv");
    }

    @Test
    @DisplayName("refus du service : mauvaise clé, conteneur absent → 400 BUCKET_STORAGE_REFUSED ; clé illisible → 400 BUCKET_INVALID")
    void serviceRefusalsAreNamed() {
        String otherKey = randomKey();
        AzureBucketStorageAdapter adapter = adapter(Map.of("mauvaise-cle", otherKey, "cle-illisible", "pas une clé", "secret-cle", KEY));

        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "mauvaise-cle"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_STORAGE_REFUSED").hasMessageNotContaining(otherKey);
        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/conteneur-absent", "secret-cle"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_STORAGE_REFUSED").hasMessageContaining("ContainerNotFound");
        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "cle-illisible"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_INVALID");
        assertThatThrownBy(() -> adapter.getChildren(TENANT, bucket("https://" + ACCOUNT + ".blob.core.windows.net/" + CONTAINER, "secret-inconnu"), "/").collectList().block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_INVALID");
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
