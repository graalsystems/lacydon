package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.CountingMinio;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Arrays;
import java.util.Random;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code Range: bytes=…} on the download of a bucket object ({@code downloadFile}) and of a library
 * ({@code downloadLibrary}), in the REAL {@code graal-api}, against a REAL MinIO behind a relay that counts
 * the bytes leaving storage (2026-10-30, preview of large Parquet files in the console). Proves: 206 +
 * {@code Content-Range} + {@code Accept-Ranges}; 416 + {@code bytes *}{@code /size}; without {@code Range},
 * the previous response; same permissions (without {@code /bucket/read}, neither object nor range); and that
 * only the range leaves S3.
 *
 * <p>Throwaway tenant {@value #TENANT} (its library storage is this MinIO): the harness tenant A
 * must stay WITHOUT storage ({@link TenantStorageNotConfiguredContextTest}).</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class RangeDownloadContextTest extends FullContextTest {

    static final String TENANT = "rg-tenant";
    static final String REALM = "rg-realm";
    static final String BUCKET = "rg-data";
    static final String LIBRARIES = "rg-bibliotheques";
    static final String DATALAKE = "rg-lac";
    static final int SIZE = 6 * 1024 * 1024;
    static final long HEADERS = 4 * 1024;
    static final MediaType BUCKET_MEDIA = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json");
    static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");

    static CountingMinio s3;
    static byte[] content;
    static String libraryId;
    static String bucketId;

    /** After the context starts (migrations run), once for the class. */
    @BeforeEach
    void seed() {
        if (s3 != null) {
            return;
        }
        s3 = CountingMinio.start();
        s3.createBucket(BUCKET);
        s3.createBucket(LIBRARIES);
        s3.createBucket(DATALAKE);
        content = new byte[SIZE];
        new Random(7).nextBytes(content);
        s3.put(BUCKET, "raw/large.parquet", content, "application/octet-stream", "large.parquet");
        libraryId = UUID.randomUUID().toString();
        s3.put(LIBRARIES, libraryId, content, "application/octet-stream", "tools.parquet");
        s3.put(DATALAKE, "exports/large.parquet", content, "application/octet-stream", "large.parquet");

        String metadata = "{"
                + "\"libraries-blob-storage-type\":\"s3\","
                + "\"libraries-blob-storage-bucket\":\"" + LIBRARIES + "\","
                + "\"libraries-blob-storage-access-id\":\"" + CountingMinio.ACCESS_KEY + "\","
                + "\"libraries-blob-storage-access-secret\":\"" + CountingMinio.SECRET_KEY + "\","
                + "\"libraries-blob-storage-region\":\"" + CountingMinio.REGION + "\","
                + "\"libraries-blob-storage-endpoint\":\"" + s3.endpoint() + "\","
                + "\"libraries-blob-storage-path-style-access\":\"true\","
                // 2026-10-31: the tenant lake (/data?download), on the same counting MinIO.
                + "\"datalake-blob-storage-type\":\"s3\","
                + "\"datalake-blob-storage-bucket\":\"" + DATALAKE + "\","
                + "\"datalake-blob-storage-access-id\":\"" + CountingMinio.ACCESS_KEY + "\","
                + "\"datalake-blob-storage-access-secret\":\"" + CountingMinio.SECRET_KEY + "\","
                + "\"datalake-blob-storage-region\":\"" + CountingMinio.REGION + "\","
                + "\"datalake-blob-storage-endpoint\":\"" + s3.endpoint() + "\","
                + "\"datalake-blob-storage-path-style-access\":\"true\"}";
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Tenant Range', '" + REALM + "', 'free', 'rg@graal.test', 'Range', '"
                        + metadata + "', now(), now()) on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('rg-user-admin', '" + TENANT + "', 'sub-rg-admin', 'rg-admin', '***************', 'rg-admin@graal.test', false, now(), now()), "
                        // Without any assignment: does not read the bucket.
                        + "('rg-user-nobody', '" + TENANT + "', 'sub-rg-nobody', 'rg-nobody', '***************', 'rg-nobody@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('rg-ra-admin', '" + TENANT + "', '0000-0000-0000-0001', 'rg-user-admin', 'user', '" + TENANT + "', 'tenant', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rg-buckets', '" + TENANT + "', 'buckets.max', 'tenant', 'tenant', 'Buckets', 'rg', null, 100000) on conflict do nothing");
    }

    @AfterAll
    static void stop() {
        if (s3 != null) {
            s3.close();
        }
    }

    private static String admin() {
        return "Bearer " + FullContext.userToken(REALM, "sub-rg-admin");
    }

    /** The "external" S3 bucket declared through the API (its keys become two tenant secrets). */
    private String bucket() {
        if (bucketId != null) {
            return bucketId;
        }
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/buckets").accept(BUCKET_MEDIA).contentType(BUCKET_MEDIA)
                .header("X-Tenant", TENANT).header("Authorization", admin())
                .bodyValue("{\"name\":\"rg-data\",\"uri\":{\"type\":\"s3\",\"path\":\"s3://" + BUCKET + "\",\"endpoint\":\""
                        + s3.endpoint() + "\",\"region\":\"" + CountingMinio.REGION + "\",\"access_key\":\"" + CountingMinio.ACCESS_KEY
                        + "\",\"secret_key\":\"" + CountingMinio.SECRET_KEY + "\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        Matcher id = ID.matcher(created.getResponseBody());
        assertThat(id.find()).isTrue();
        bucketId = id.group(1);
        return bucketId;
    }

    /** The WHOLE object (6 MiB) exceeds the 256 KiB that the test client buffers by default. */
    private org.springframework.test.web.reactive.server.WebTestClient large() {
        return this.client.mutate().codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build();
    }

    private EntityExchangeResult<byte[]> object(String authorization, String range) {
        s3.reset();
        return large().get().uri("/api/v1/buckets/" + bucket() + "/data?download&path=raw/large.parquet")
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Tenant", TENANT).header("Authorization", authorization)
                .headers(h -> {
                    if (range != null) {
                        h.set(HttpHeaders.RANGE, range);
                    }
                })
                .exchange().expectBody(byte[].class).returnResult();
    }

    private EntityExchangeResult<byte[]> library(String range) {
        s3.reset();
        return large().get().uri("/api/v1/libraries/" + libraryId)
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Tenant", TENANT).header("Authorization", admin())
                .headers(h -> {
                    if (range != null) {
                        h.set(HttpHeaders.RANGE, range);
                    }
                })
                .exchange().expectBody(byte[].class).returnResult();
    }

    @Test
    @DisplayName("object of a bucket, bytes=-65536: 206, Content-Range, and only ~64 KiB out of S3 (6 MiB object)")
    void aBucketObjectTail() {
        EntityExchangeResult<byte[]> r = object(admin(), "bytes=-65536");

        assertThat(r.getStatus().value()).isEqualTo(206);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes " + (SIZE - 65536) + "-" + (SIZE - 1) + "/" + SIZE);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(r.getResponseHeaders().getContentLength()).isEqualTo(65536);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("raw/large.parquet");
        assertThat(r.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, SIZE - 65536, SIZE));
        assertThat(s3.bytesFromStorage()).as("bytes out of S3").isGreaterThanOrEqualTo(65536).isLessThan(65536 + HEADERS);
    }

    @Test
    @DisplayName("object of a bucket, bytes=a-b then outside the object: exact 206, then 416 “bytes */size”")
    void aBucketObjectMiddleAndBeyond() {
        EntityExchangeResult<byte[]> middle = object(admin(), "bytes=4-1027");
        assertThat(middle.getStatus().value()).isEqualTo(206);
        assertThat(middle.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 4-1027/" + SIZE);
        assertThat(middle.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, 4, 1028));
        assertThat(s3.bytesFromStorage()).isLessThan(1024 + HEADERS);

        EntityExchangeResult<byte[]> beyond = object(admin(), "bytes=" + SIZE + "-");
        assertThat(beyond.getStatus().value()).isEqualTo(416);
        assertThat(beyond.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */" + SIZE);
        assertThat(beyond.getResponseBody()).isNullOrEmpty();
    }

    @Test
    @DisplayName("without Range, or a range to ignore: 200, the whole object, as before (+ Accept-Ranges: bytes)")
    void withoutRangeNothingChanges() {
        for (String range : new String[]{null, "bytes=0-1,4-5", "items=0-9"}) {
            EntityExchangeResult<byte[]> r = object(admin(), range);
            assertThat(r.getStatus().value()).as(String.valueOf(range)).isEqualTo(200);
            assertThat(r.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isNull();
            assertThat(r.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
            assertThat(r.getResponseHeaders().getContentLength()).isEqualTo(SIZE);
            assertThat(r.getResponseBody()).isEqualTo(content);
        }
    }

    @Test
    @DisplayName("same permissions: without /bucket/read, a range opens nothing, and nothing comes out of S3")
    void aRangeOpensNothing() {
        bucket();
        EntityExchangeResult<byte[]> r = object("Bearer " + FullContext.userToken(REALM, "sub-rg-nobody"), "bytes=-1024");
        assertThat(r.getStatus().value()).isIn(403, 404);
        assertThat(s3.bytesFromStorage()).isZero();
    }

    private EntityExchangeResult<byte[]> datalake(String range) {
        s3.reset();
        return large().get().uri("/api/v1/data?download&path=exports/large.parquet")
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Tenant", TENANT).header("Authorization", admin())
                .headers(h -> {
                    if (range != null) {
                        h.set(HttpHeaders.RANGE, range);
                    }
                })
                .exchange().expectBody(byte[].class).returnResult();
    }

    @Test
    @DisplayName("2026-10-31, the tenant's lake (/data?download): bytes=-65536 → 206 and ~64 KiB out of S3; exact a-b; outside the file → 416; without Range → whole 200 + Accept-Ranges")
    void aDatalakeFile() {
        EntityExchangeResult<byte[]> tail = datalake("bytes=-65536");
        assertThat(tail.getStatus().value()).as(new String(tail.getResponseBody() == null ? new byte[0] : tail.getResponseBody())).isEqualTo(206);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes " + (SIZE - 65536) + "-" + (SIZE - 1) + "/" + SIZE);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(tail.getResponseHeaders().getContentLength()).isEqualTo(65536);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("exports/large.parquet");
        assertThat(tail.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, SIZE - 65536, SIZE));
        assertThat(s3.bytesFromStorage()).as("bytes out of S3").isGreaterThanOrEqualTo(65536).isLessThan(65536 + HEADERS);

        EntityExchangeResult<byte[]> middle = datalake("bytes=4-1027");
        assertThat(middle.getStatus().value()).isEqualTo(206);
        assertThat(middle.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 4-1027/" + SIZE);
        assertThat(middle.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, 4, 1028));

        EntityExchangeResult<byte[]> beyond = datalake("bytes=" + SIZE + "-");
        assertThat(beyond.getStatus().value()).isEqualTo(416);
        assertThat(beyond.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */" + SIZE);

        EntityExchangeResult<byte[]> whole = datalake(null);
        assertThat(whole.getStatus().value()).isEqualTo(200);
        assertThat(whole.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isNull();
        assertThat(whole.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(whole.getResponseHeaders().getContentLength()).isEqualTo(SIZE);
        assertThat(whole.getResponseBody()).isEqualTo(content);
    }

    @Test
    @DisplayName("library: bytes=-1024 → 206 (uploaded name in Content-Disposition), ~1 KiB out of S3; without Range → whole 200")
    void aLibrary() {
        EntityExchangeResult<byte[]> tail = library("bytes=-1024");
        assertThat(tail.getStatus().value()).isEqualTo(206);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes " + (SIZE - 1024) + "-" + (SIZE - 1) + "/" + SIZE);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("tools.parquet");
        assertThat(tail.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, SIZE - 1024, SIZE));
        assertThat(s3.bytesFromStorage()).isLessThan(1024 + HEADERS);

        EntityExchangeResult<byte[]> unsatisfiable = library("bytes=-0");
        assertThat(unsatisfiable.getStatus().value()).isEqualTo(416);
        assertThat(unsatisfiable.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */" + SIZE);

        EntityExchangeResult<byte[]> whole = library(null);
        assertThat(whole.getStatus().value()).isEqualTo(200);
        assertThat(whole.getResponseBody()).isEqualTo(content);
    }
}
