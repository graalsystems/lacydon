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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.BodyInserters;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/v1/data}, the tenant's data lake (uploads, file outputs of SQL jobs): the whole lake belongs to the
 * tenant, so it asks for the bucket permissions ON THE TENANT — {@code /bucket/read} to list and download,
 * {@code /bucket/edit} to upload, {@code /bucket/delete} to delete. A permission on one bucket opens nothing here.
 * Real {@code graal-api}, real MinIO.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class DataLakeRightsContextTest extends FullContextTest {

    static final String TENANT = "lk-tenant";
    static final String REALM = "lk-realm";
    static final String LAKE = "lk-lake";
    static final MediaType FILE = MediaType.parseMediaType("application/vnd.graal.systems.v1.file+json");

    static CountingMinio s3;

    @BeforeEach
    void seed() {
        if (s3 == null) {
            s3 = CountingMinio.start();
            s3.createBucket(LAKE);
        }
        s3.put(LAKE, "sql-results/job/run/result.csv", "secret,1\n".getBytes(StandardCharsets.UTF_8), "text/csv", "result.csv");

        String metadata = "{\"datalake-blob-storage-type\":\"s3\","
                + "\"datalake-blob-storage-bucket\":\"" + LAKE + "\","
                + "\"datalake-blob-storage-access-id\":\"" + CountingMinio.ACCESS_KEY + "\","
                + "\"datalake-blob-storage-access-secret\":\"" + CountingMinio.SECRET_KEY + "\","
                + "\"datalake-blob-storage-region\":\"" + CountingMinio.REGION + "\","
                + "\"datalake-blob-storage-endpoint\":\"" + s3.endpoint() + "\","
                + "\"datalake-blob-storage-path-style-access\":\"true\"}";
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Tenant Lake', '" + REALM + "', 'free', 'lk@graal.test', 'Lake', '"
                        + metadata + "', now(), now()) on conflict (id) do update set metadata = excluded.metadata");
        // A user with no assignment, a tenant member, the owner of ONE bucket, then the tenant-wide holders.
        user("lk-nobody", null, null, null);
        user("lk-member", "0000-0000-0000-0003", "tenant", TENANT);
        user("lk-onebucket", "0000-0000-0000-0020", "bucket", "lk-some-bucket");
        user("lk-reader", "0000-0000-0000-0022", "tenant", TENANT);
        user("lk-writer", "0000-0000-0000-0021", "tenant", TENANT);
        user("lk-privileged", "0000-0000-0000-0002", "tenant", TENANT);
    }

    private static void user(String id, String role, String type, String resource) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) "
                + "values ('" + id + "', '" + TENANT + "', 'sub-" + id + "', '" + id + "', '***************', '" + id
                + "@graal.test', false, now(), now()) on conflict do nothing");
        if (role != null) {
            FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                    + "resource_type, created, updated) values ('ra-" + id + "', '" + TENANT + "', '" + role + "', '" + id
                    + "', 'user', '" + resource + "', '" + type + "', now(), now()) on conflict do nothing");
        }
    }

    @AfterAll
    static void stop() {
        if (s3 != null) {
            s3.close();
            s3 = null;
        }
    }

    private EntityExchangeResult<String> call(String who, HttpMethod method, String uri, MediaType accept) {
        return this.client.method(method).uri(uri).accept(accept)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-" + who))
                .exchange().expectBody(String.class).returnResult();
    }

    private int list(String who) {
        return call(who, HttpMethod.GET, "/api/v1/data?path=sql-results/job/run/", FILE).getStatus().value();
    }

    private EntityExchangeResult<String> download(String who) {
        return call(who, HttpMethod.GET, "/api/v1/data?download&path=sql-results/job/run/result.csv", MediaType.APPLICATION_OCTET_STREAM);
    }

    private int upload(String who) {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", "secret,2\n".getBytes(StandardCharsets.UTF_8)).filename("result.csv").contentType(MediaType.TEXT_PLAIN);
        return this.client.post().uri("/api/v1/data?path=sql-results/job/run/").accept(MediaType.MULTIPART_FORM_DATA)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-" + who))
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(body.build()))
                .exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    private int delete(String who) {
        return call(who, HttpMethod.DELETE, "/api/v1/data?path=sql-results/job/run/result.csv", MediaType.ALL).getStatus().value();
    }

    @Test
    @DisplayName("without a bucket permission on the tenant: no list, download, upload or delete, and nothing reaches the storage")
    void nothingWithoutAPermissionOnTheTenant() {
        for (String who : new String[]{"lk-nobody", "lk-member", "lk-onebucket"}) {
            s3.reset();
            assertThat(list(who)).as("%s lists", who).isEqualTo(403);
            assertThat(download(who).getStatus().value()).as("%s downloads", who).isEqualTo(403);
            assertThat(upload(who)).as("%s uploads", who).isEqualTo(403);
            assertThat(delete(who)).as("%s deletes", who).isEqualTo(403);
            assertThat(s3.connections()).as("%s reaches the storage", who).isZero();
        }
    }

    @Test
    @DisplayName("/bucket/read on the tenant: lists and downloads, neither uploads nor deletes")
    void aReaderReads() {
        assertThat(list("lk-reader")).isEqualTo(200);
        assertThat(download("lk-reader").getResponseBody()).isEqualTo("secret,1\n");
        assertThat(upload("lk-reader")).isEqualTo(403);
        assertThat(delete("lk-reader")).isEqualTo(403);
    }

    @Test
    @DisplayName("/bucket/edit on the tenant uploads but does not delete; /bucket/* does everything")
    void writersAndDeleters() {
        assertThat(upload("lk-writer")).isEqualTo(201);
        assertThat(delete("lk-writer")).isEqualTo(403);
        assertThat(list("lk-privileged")).isEqualTo(200);
        assertThat(upload("lk-privileged")).isEqualTo(201);
        assertThat(download("lk-privileged").getStatus().value()).isEqualTo(200);
        assertThat(delete("lk-privileged")).isEqualTo(202);
    }

    @Test
    @DisplayName("a download that accepts anything serves the file, not the listing of its folder")
    void downloadAcceptingAnything() {
        assertThat(call("lk-reader", HttpMethod.GET, "/api/v1/data?download&path=sql-results/job/run/result.csv", MediaType.ALL)
                .getResponseBody()).isEqualTo("secret,1\n");
    }
}
