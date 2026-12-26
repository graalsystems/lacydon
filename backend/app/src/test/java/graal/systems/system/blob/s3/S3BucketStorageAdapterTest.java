// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.blob.s3;

import graal.systems.core.SystemAuthentications;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.S3Uri;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An {@code s3} bucket outside AWS must be addressed path-style: otherwise the SDK looks up
 * {@code <bucket>.<host>} and {@code GET /buckets/{id}/data} returns 400 (measured on 2026-09-28).
 */
class S3BucketStorageAdapterTest {

    @Test
    void pathStyleOutsideAwsVirtualHostedOnAws() {
        assertTrue(S3BucketStorageAdapter.pathStyleFor("http://host.k3d.internal:8333"));
        assertTrue(S3BucketStorageAdapter.pathStyleFor("https://s3.gra.io.cloud.ovh.net"));
        assertTrue(S3BucketStorageAdapter.pathStyleFor("http://10.0.40.1"));
        assertFalse(S3BucketStorageAdapter.pathStyleFor("https://s3.eu-west-3.amazonaws.com"));
        assertFalse(S3BucketStorageAdapter.pathStyleFor("https://amazonaws.com"));
        assertFalse(S3BucketStorageAdapter.pathStyleFor(""));
        assertFalse(S3BucketStorageAdapter.pathStyleFor(null));
    }

    /**
     * The bucket's keys are read ON BEHALF OF THE PLATFORM: a caller who has /bucket/read must
     * not need Secret Reader on the raw keys (agent-mcp had been getting 400 since R2.1).
     */
    @Test
    void bucketKeysAreReadUnderSystemAuthentication() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        java.util.List<String> subjects = new java.util.ArrayList<>();
        when(secrets.findSecretById(any(), any())).thenAnswer(invocation -> Mono.deferContextual(ctx ->
                org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                        .map(c -> {
                            subjects.add(c.getAuthentication().getPrincipal() instanceof org.springframework.security.oauth2.jwt.Jwt jwt ? jwt.getSubject() : String.valueOf(c.getAuthentication().getPrincipal()));
                            return secret("value");
                        })));
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(mock(S3BlobStorageClient.class), secrets);

        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint("http://host.k3d.internal:8333");
        uri.setRegion("us-east-1");
        uri.setAccessKey("key");
        uri.setSecretKey("secret");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        Metadata metadata = adapter.toMetadata(tenant, bucket).block();

        assertEquals("value", metadata.any().get("bucket-blob-storage-access-id"));
        assertEquals(2, subjects.size());
        assertTrue(subjects.stream().allMatch(graal.systems.core.SystemAuthentications.SUBJECT::equals),
                "read outside system authentication: " + subjects);
    }

    @Test
    void metadataOfANonAwsS3BucketCarriesPathStyle() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("key"))).thenReturn(Mono.just(secret("AKIA")));
        when(secrets.findSecretById(any(), eq("secret"))).thenReturn(Mono.just(secret("s3cr3t")));
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(mock(S3BlobStorageClient.class), secrets);

        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint("http://host.k3d.internal:8333");
        uri.setRegion("us-east-1");
        uri.setAccessKey("key");
        uri.setSecretKey("secret");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);

        Metadata metadata = adapter.toMetadata(new Tenant(), bucket).block();

        assertEquals("true", String.valueOf(metadata.any().get("bucket-blob-storage-path-style-access")));
        assertEquals("energie-demo", metadata.any().get("bucket-blob-storage-bucket"));
    }

    /**
     * {@code /} is the documented default value of {@code GET /buckets/{id}/data}: it must
     * list the ROOT of the bucket, for any client — console as well as MCP server.
     */
    @Test
    void theSlashAndTheEmptyPathListTheRoot() {
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "/"));
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", ""));
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "//"));
        assertEquals("", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/", "/"));
    }

    @Test
    void aDirectoryListsItsContentWithOrWithoutSlash() {
        assertEquals("raw/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "raw/"));
        assertEquals("raw/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "/raw"));
        assertEquals("raw/eco2mix/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo", "/raw/eco2mix"));
    }

    @Test
    void aBucketWithABaseListsItsBaseAtTheRootAndSeparatesTheBaseFromThePath() {
        assertEquals("base/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/base", "/"));
        assertEquals("base/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/base/", ""));
        assertEquals("base/raw/", S3BucketStorageAdapter.listingPrefix("s3://energie-demo/base", "raw"));
        // An object key takes no trailing slash, but the base stays separated from the path
        // (the former concatenation produced "baseraw/x.csv").
        assertEquals("base/raw/x.csv", S3BucketStorageAdapter.keyFor("s3://energie-demo/base", "raw/x.csv"));
        assertEquals("raw/x.csv", S3BucketStorageAdapter.keyFor("s3://energie-demo", "/raw/x.csv"));
    }

    @Test
    void getChildrenOnSlashAsksS3ForTheEmptyPrefix() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("key"))).thenReturn(Mono.just(secret("AKIA")));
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
     * Lot L07 (F1.2): beyond 1,000 keys, S3 returns a truncated page and a continuation token.
     * Before, only the first page was read: the following folders did not exist for the console.
     */
    @Test
    void getChildrenFollowsContinuationTokens() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("key"))).thenReturn(Mono.just(secret("AKIA")));
        when(secrets.findSecretById(any(), eq("secret"))).thenReturn(Mono.just(secret("s3cr3t")));
        S3BlobStorageClient client = mock(S3BlobStorageClient.class);
        S3AsyncClient s3 = mock(S3AsyncClient.class);
        when(client.s3Client(any(), eq(S3BucketStorageAdapter.BUCKET))).thenReturn(s3);
        List<String> tokens = new java.util.ArrayList<>();
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
            ListObjectsV2Request r = invocation.getArgument(0);
            tokens.add(String.valueOf(r.continuationToken()));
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

        assertEquals(List.of("null", "p2", "p3"), tokens);
        assertEquals(List.of("a/", "b/", "c/"), children.stream().map(File::getName).toList());
    }

    /** The sensor of file triggers: every page up to the limit, and no page after it. */
    @Test
    void listObjectsFollowsThePagesUpToTheLimit() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), eq("key"))).thenReturn(Mono.just(secret("AKIA")));
        when(secrets.findSecretById(any(), eq("secret"))).thenReturn(Mono.just(secret("s3cr3t")));
        S3BlobStorageClient client = mock(S3BlobStorageClient.class);
        S3AsyncClient s3 = mock(S3AsyncClient.class);
        when(client.s3Client(any(), eq(S3BucketStorageAdapter.BUCKET))).thenReturn(s3);
        List<String> tokens = new java.util.ArrayList<>();
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
            ListObjectsV2Request r = invocation.getArgument(0);
            tokens.add(String.valueOf(r.continuationToken()));
            int page = r.continuationToken() == null ? 0 : Integer.parseInt(r.continuationToken());
            return CompletableFuture.completedFuture(ListObjectsV2Response.builder()
                    .contents(S3Object.builder().key(page + "-a").build(), S3Object.builder().key(page + "-b").build())
                    .isTruncated(page < 3).nextContinuationToken(String.valueOf(page + 1)).build());
        });
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(client, secrets);

        assertEquals(List.of("0-a", "0-b", "1-a"), adapter.listObjects(new Tenant(), bucket(), "", 3)
                .map(graal.systems.system.StoredObject::key).collectList().block());
        assertEquals(List.of("null", "1"), tokens);
        assertEquals(8, adapter.listObjects(new Tenant(), bucket(), "", 100).count().block());
    }

    /** The second page is never answered: the listing ends, with a refusal the owner of a trigger can read. */
    @Test
    void aStorageThatStopsAnsweringIsARefusal() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), any())).thenReturn(Mono.just(secret("value")));
        S3BlobStorageClient client = mock(S3BlobStorageClient.class);
        S3AsyncClient s3 = mock(S3AsyncClient.class);
        when(client.s3Client(any(), eq(S3BucketStorageAdapter.BUCKET))).thenReturn(s3);
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(CompletableFuture.completedFuture(ListObjectsV2Response.builder()
                        .contents(S3Object.builder().key("a").build()).isTruncated(true).nextContinuationToken("2").build()),
                new CompletableFuture<>());
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(client, secrets);
        adapter.setListTimeout(java.time.Duration.ofSeconds(1));

        InternalException refusal = assertThrows(InternalException.class,
                () -> adapter.listObjects(new Tenant(), bucket(), "", 10).collectList().block(java.time.Duration.ofSeconds(20)));

        assertEquals("BUCKET_STORAGE_REFUSED", refusal.getError().getCode());
    }

    /** A missing secret completed empty: the sensor took the baseline of an EMPTY bucket. */
    @Test
    void aMissingCredentialIsAnErrorNotAnEmptyBucket() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), any())).thenReturn(Mono.empty());
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(mock(S3BlobStorageClient.class), secrets);

        InternalException refusal = assertThrows(InternalException.class,
                () -> adapter.listObjects(new Tenant(), bucket(), "", 10).collectList().block());

        assertEquals("BUCKET_INVALID", refusal.getError().getCode());
    }

    @Test
    void aManagedBucketWithoutEndpointSaysSo() {
        SecretManagerInputPort secrets = mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), any())).thenReturn(Mono.just(secret("value")));
        S3BucketStorageAdapter adapter = new S3BucketStorageAdapter(mock(S3BlobStorageClient.class), secrets);
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://managed");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);

        InternalException refusal = assertThrows(InternalException.class, () -> adapter.toMetadata(new Tenant(), bucket).block());

        assertEquals("BUCKET_INVALID", refusal.getError().getCode());
    }

    private static Bucket bucket() {
        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint("http://host.k3d.internal:8333");
        uri.setRegion("us-east-1");
        uri.setAccessKey("key");
        uri.setSecretKey("secret");
        Bucket bucket = new Bucket();
        bucket.setUri(uri);
        return bucket;
    }

    private static Secret secret(String value) {
        Secret s = new Secret();
        s.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return s;
    }
}
