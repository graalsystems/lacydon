// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.blob.s3;

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.system.S3Uri;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Un bucket {@code s3} hors AWS doit être adressé en path-style : sinon le SDK cherche
 * {@code <bucket>.<hôte>} et {@code GET /buckets/{id}/data} rend 400 (mesuré le 2026-09-28).
 */
class S3BucketStorageAdapterTest {

    @Test
    void pathStyleHorsAwsVirtualHostedSurAws() {
        assertTrue(S3BucketStorageAdapter.pathStyleFor("http://host.k3d.internal:8333"));
        assertTrue(S3BucketStorageAdapter.pathStyleFor("https://s3.gra.io.cloud.ovh.net"));
        assertTrue(S3BucketStorageAdapter.pathStyleFor("http://10.0.40.1"));
        assertFalse(S3BucketStorageAdapter.pathStyleFor("https://s3.eu-west-3.amazonaws.com"));
        assertFalse(S3BucketStorageAdapter.pathStyleFor("https://amazonaws.com"));
        assertFalse(S3BucketStorageAdapter.pathStyleFor(""));
        assertFalse(S3BucketStorageAdapter.pathStyleFor(null));
    }

    /**
     * Les clés du bucket sont lues AU NOM DE LA PLATEFORME : un appelant qui a /bucket/read ne doit
     * pas avoir besoin de Secret Reader sur les clés brutes (agent-mcp recevait 400 depuis R2.1).
     */
    @Test
    void lesClesDuBucketSontLuesSousLAuthentificationSysteme() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        java.util.List<String> sujets = new java.util.ArrayList<>();
        when(secrets.findSecretById(any(), any())).thenAnswer(invocation -> Mono.deferContextual(ctx ->
                org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                        .map(c -> {
                            sujets.add(c.getAuthentication().getPrincipal() instanceof org.springframework.security.oauth2.jwt.Jwt jwt ? jwt.getSubject() : String.valueOf(c.getAuthentication().getPrincipal()));
                            return secret("valeur");
                        })));
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(mock(S3BlobStorageClient.class), secrets);

        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint("http://host.k3d.internal:8333");
        uri.setRegion("us-east-1");
        uri.setAccessKey("cle");
        uri.setSecretKey("secret");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        Metadata metadata = adapter.toMetadata(tenant, bucket).block();

        assertEquals("valeur", metadata.any().get("bucket-blob-storage-access-id"));
        assertEquals(2, sujets.size());
        assertTrue(sujets.stream().allMatch(graal.systems.core.SystemAuthentications.SUBJECT::equals),
                "lecture hors authentification système : " + sujets);
    }

    @Test
    void lesMetadonneesDunBucketS3HorsAwsPortentLePathStyle() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("cle"))).thenReturn(Mono.just(secret("AKIA")));
        when(secrets.findSecretById(any(), eq("secret"))).thenReturn(Mono.just(secret("s3cr3t")));
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(mock(S3BlobStorageClient.class), secrets);

        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint("http://host.k3d.internal:8333");
        uri.setRegion("us-east-1");
        uri.setAccessKey("cle");
        uri.setSecretKey("secret");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);

        Metadata metadata = adapter.toMetadata(new Tenant(), bucket).block();

        assertEquals("true", String.valueOf(metadata.any().get("bucket-blob-storage-path-style-access")));
        assertEquals("energie-demo", metadata.any().get("bucket-blob-storage-bucket"));
    }

    /**
     * {@code /} est la valeur par défaut documentée de {@code GET /buckets/{id}/data} : elle doit
     * lister la RACINE du bucket, pour tout client — console comme serveur MCP.
     */
    @Test
    void leSlashEtLeCheminVideListentLaRacine() {
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "/"));
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", ""));
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "//"));
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/", "/"));
    }

    @Test
    void unRepertoireSeListeParSonContenuAvecOuSansSlash() {
        assertEquals("raw/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "raw/"));
        assertEquals("raw/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "/raw"));
        assertEquals("raw/eco2mix/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "/raw/eco2mix"));
    }

    @Test
    void unBucketABaseListeSaBaseALaRacineEtSepareLaBaseDuChemin() {
        assertEquals("base/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/base", "/"));
        assertEquals("base/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/base/", ""));
        assertEquals("base/raw/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/base", "raw"));
        // Une clé d'objet ne prend pas de slash final, mais la base reste séparée du chemin
        // (l'ancienne concaténation rendait « baseraw/x.csv »).
        assertEquals("base/raw/x.csv", S3BucketStorageAdapter.keyFor("s3://energie-demo/base", "raw/x.csv"));
        assertEquals("raw/x.csv", S3BucketStorageAdapter.keyFor("s3://energie-demo", "/raw/x.csv"));
    }

    @Test
    void getChildrenSurSlashDemandeAS3LePrefixeVide() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("cle"))).thenReturn(Mono.just(secret("AKIA")));
        when(secrets.findSecretById(any(), eq("secret"))).thenReturn(Mono.just(secret("s3cr3t")));
        S3BlobStorageClient client = mock(S3BlobStorageClient.class);
        S3AsyncClient s3 = mock(S3AsyncClient.class);
        when(client.s3Client(any(), eq(S3BucketStorageAdapter.BUCKET))).thenReturn(s3);
        ArgumentCaptor<ListObjectsV2Request> request = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        when(s3.listObjectsV2(request.capture()))
                .thenReturn(CompletableFuture.completedFuture(ListObjectsV2Response.builder()
                        .commonPrefixes(CommonPrefix.builder().prefix("raw/").build())
                        .build()));
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(client, secrets);

        List<File> children = adapter.getChildren(new Tenant(), bucket(), "/").collectList().block();

        assertEquals("", request.getValue().prefix());
        assertEquals("/", request.getValue().delimiter());
        assertEquals(1, children.size());
        assertEquals("raw/", children.get(0).getName());
        assertEquals("raw/", children.get(0).getPath());
        assertTrue(children.get(0).isDirectory());
    }

    /**
     * Lot L07 (F1.2) : au-delà de 1 000 clés, S3 rend une page tronquée et un jeton de continuation.
     * Avant, seule la première page était lue : les dossiers suivants n'existaient pas pour la console.
     */
    @Test
    void getChildrenSuitLesJetonsDeContinuation() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("cle"))).thenReturn(Mono.just(secret("AKIA")));
        when(secrets.findSecretById(any(), eq("secret"))).thenReturn(Mono.just(secret("s3cr3t")));
        S3BlobStorageClient client = mock(S3BlobStorageClient.class);
        S3AsyncClient s3 = mock(S3AsyncClient.class);
        when(client.s3Client(any(), eq(S3BucketStorageAdapter.BUCKET))).thenReturn(s3);
        List<String> jetons = new java.util.ArrayList<>();
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
            ListObjectsV2Request r = invocation.getArgument(0);
            jetons.add(String.valueOf(r.continuationToken()));
            ListObjectsV2Response.Builder page = ListObjectsV2Response.builder();
            if (r.continuationToken() == null) {
                page.commonPrefixes(CommonPrefix.builder().prefix("a/").build()).isTruncated(true).nextContinuationToken("p2");
            } else if ("p2".equals(r.continuationToken())) {
                page.commonPrefixes(CommonPrefix.builder().prefix("b/").build()).isTruncated(true).nextContinuationToken("p3");
            } else {
                page.commonPrefixes(CommonPrefix.builder().prefix("c/").build()).isTruncated(false);
            }
            return CompletableFuture.completedFuture(page.build());
        });
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(client, secrets);

        List<File> children = adapter.getChildren(new Tenant(), bucket(), "/").collectList().block();

        assertEquals(List.of("null", "p2", "p3"), jetons);
        assertEquals(List.of("a/", "b/", "c/"), children.stream().map(File::getName).toList());
    }

    private static Bucket bucket() {
        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint("http://host.k3d.internal:8333");
        uri.setRegion("us-east-1");
        uri.setAccessKey("cle");
        uri.setSecretKey("secret");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);
        return bucket;
    }

    private static Secret secret(String valeur) {
        Secret s = new Secret();
        s.setData(Base64.getEncoder().encodeToString(valeur.getBytes(StandardCharsets.UTF_8)));
        return s;
    }
}
