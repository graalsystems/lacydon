package graal.systems.system.iceberg;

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
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The flaw and its fix, against a REAL Ceph RGW (control review of 2026-10-02, item a), with
 * the production code: {@link TenantS3Isolation} (STS + bucket policy) and
 * {@link S3RequestSigner}. The run adds UNSIGNED headers to a request signed by the facade.
 *
 * <p>Skipped without RGW. To run it (RGW 19.2 in a container, STS enabled, role created — see
 * {@code docs/handoff/sql-trino-iceberg.md}): {@code GRAAL_TEST_RGW_ENDPOINT},
 * {@code GRAAL_TEST_RGW_ACCESS_KEY}, {@code GRAAL_TEST_RGW_SECRET_KEY}, {@code GRAAL_TEST_RGW_ROLE_ARN}
 * (bucket {@code graal-iceberg}).</p>
 */
class TenantS3IsolationRgwTest {

    private static final String BUCKET = "graal-iceberg";
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    @DisplayName("real RGW: copy (PUT and UploadPartCopy), public ACL, grants and access outside the prefix refused; normal write accepted")
    void againstARealRgw() throws Exception {
        String endpoint = System.getenv("GRAAL_TEST_RGW_ENDPOINT");
        Assumptions.assumeTrue(endpoint != null && !endpoint.isBlank(), "GRAAL_TEST_RGW_ENDPOINT absent: no test RGW");
        String ak = System.getenv("GRAAL_TEST_RGW_ACCESS_KEY");
        String sk = System.getenv("GRAAL_TEST_RGW_SECRET_KEY");
        IcebergSettings settings = new IcebergSettings("jdbc:postgresql://pg/iceberg", "u", "p", "graal", "s3://" + BUCKET + "/",
                endpoint, endpoint, "us-east-1", ak, sk, "http://api:8080");
        S3Client warehouse = S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ak, sk)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
        warehouse.putObject(b -> b.bucket(BUCKET).key("t_other/secret.txt"), RequestBody.fromString("TENANT B DATA"));

        TenantS3Isolation isolation = new TenantS3Isolation(settings, System.getenv("GRAAL_TEST_RGW_ROLE_ARN"), BUCKET);
        TenantS3Isolation.TenantCredentials c = isolation.credentials("t_energie_demo/");
        S3RequestSigner signer = new S3RequestSigner(c.accessKey(), c.secretKey(), c.sessionToken());
        String obj = endpoint + "/" + BUCKET + "/t_energie_demo/proof.txt";
        Map<String, String> copy = Map.of("x-amz-copy-source", BUCKET + "/t_other/secret.txt");

        Map<String, Integer> got = new LinkedHashMap<>();
        got.put("PUT normal", send(signer, "PUT", obj, Map.of(), "my data"));
        got.put("GET normal", send(signer, "GET", obj, Map.of(), null));
        got.put("PUT + unsigned copy-source", send(signer, "PUT", obj, copy, ""));
        got.put("PUT + unsigned x-amz-acl public-read", send(signer, "PUT", obj, Map.of("x-amz-acl", "public-read"), "x"));
        got.put("PUT + unsigned x-amz-grant-read", send(signer, "PUT", obj,
                Map.of("x-amz-grant-read", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""), "x"));
        got.put("GET t_other/secret.txt", send(signer, "GET", endpoint + "/" + BUCKET + "/t_other/secret.txt", Map.of(), null));
        got.put("PUT t_other/x", send(signer, "PUT", endpoint + "/" + BUCKET + "/t_other/x.txt", Map.of(), "x"));
        got.put("DELETE t_other/secret.txt", send(signer, "DELETE", endpoint + "/" + BUCKET + "/t_other/secret.txt", Map.of(), null));
        String up = warehouse.createMultipartUpload(b -> b.bucket(BUCKET).key("t_energie_demo/mp.bin")).uploadId();
        got.put("UploadPartCopy + unsigned copy-source", send(signer, "PUT",
                endpoint + "/" + BUCKET + "/t_energie_demo/mp.bin?partNumber=1&uploadId=" + up, copy, ""));
        got.put("UploadPart normal", send(signer, "PUT",
                endpoint + "/" + BUCKET + "/t_energie_demo/mp.bin?partNumber=2&uploadId=" + up, Map.of(), "part"));
        warehouse.abortMultipartUpload(b -> b.bucket(BUCKET).key("t_energie_demo/mp.bin").uploadId(up));
        got.forEach((k, v) -> System.out.println("RGW " + k + " -> " + v));

        assertThat(got.get("PUT normal")).isEqualTo(200);
        assertThat(got.get("GET normal")).isEqualTo(200);
        assertThat(got.get("UploadPart normal")).isEqualTo(200);
        for (String refused : List.of("PUT + unsigned copy-source", "PUT + unsigned x-amz-acl public-read",
                "PUT + unsigned x-amz-grant-read", "GET t_other/secret.txt", "PUT t_other/x", "DELETE t_other/secret.txt",
                "UploadPartCopy + unsigned copy-source")) {
            assertThat(got.get(refused)).as(refused).isEqualTo(403);
        }
        assertThat(warehouse.getObjectAsBytes(b -> b.bucket(BUCKET).key("t_energie_demo/proof.txt")).asUtf8String()).isEqualTo("my data");
        assertThat(warehouse.getObjectAsBytes(b -> b.bucket(BUCKET).key("t_other/secret.txt")).asUtf8String()).isEqualTo("TENANT B DATA");
    }

    /** Signed by the facade (like `/v1/aws/s3/sign`), then the "run" adds its unsigned headers. */
    private int send(S3RequestSigner signer, String method, String url, Map<String, String> unsigned, String body) throws Exception {
        Map<String, String> signed = signer.sign(method, URI.create(url), Map.of(), "us-east-1", Instant.now());
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        signed.forEach(b::header);
        unsigned.forEach(b::header);
        return this.http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
