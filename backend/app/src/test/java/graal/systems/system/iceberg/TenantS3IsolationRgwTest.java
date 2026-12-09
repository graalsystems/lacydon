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
 * La faille et son correctif, contre un VRAI Ceph RGW (revue de contrôle du 2026-10-02, point a), avec
 * le code de production : {@link TenantS3Isolation} (STS + politique du bucket) et
 * {@link S3RequestSigner}. Le run ajoute des en-têtes NON SIGNÉS à une requête signée par la façade.
 *
 * <p>Sauté sans RGW. Pour le jouer (RGW 19.2 en conteneur, STS activé, rôle créé — voir
 * {@code docs/handoff/sql-trino-iceberg.md}) : {@code GRAAL_TEST_RGW_ENDPOINT},
 * {@code GRAAL_TEST_RGW_ACCESS_KEY}, {@code GRAAL_TEST_RGW_SECRET_KEY}, {@code GRAAL_TEST_RGW_ROLE_ARN}
 * (bucket {@code graal-iceberg}).</p>
 */
class TenantS3IsolationRgwTest {

    private static final String BUCKET = "graal-iceberg";
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    @DisplayName("RGW réel : copie (PUT et UploadPartCopy), ACL publique, grants et accès hors préfixe refusés ; écriture normale acceptée")
    void againstARealRgw() throws Exception {
        String endpoint = System.getenv("GRAAL_TEST_RGW_ENDPOINT");
        Assumptions.assumeTrue(endpoint != null && !endpoint.isBlank(), "GRAAL_TEST_RGW_ENDPOINT absent : pas de RGW de test");
        String ak = System.getenv("GRAAL_TEST_RGW_ACCESS_KEY");
        String sk = System.getenv("GRAAL_TEST_RGW_SECRET_KEY");
        IcebergSettings settings = new IcebergSettings("jdbc:postgresql://pg/iceberg", "u", "p", "graal", "s3://" + BUCKET + "/",
                endpoint, endpoint, "us-east-1", ak, sk, "http://api:8080");
        S3Client warehouse = S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ak, sk)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .httpClient(UrlConnectionHttpClient.create()).build();
        warehouse.putObject(b -> b.bucket(BUCKET).key("t_autre/secret.txt"), RequestBody.fromString("DONNEES DU LOCATAIRE B"));

        TenantS3Isolation isolation = new TenantS3Isolation(settings, System.getenv("GRAAL_TEST_RGW_ROLE_ARN"), BUCKET);
        TenantS3Isolation.TenantCredentials c = isolation.credentials("t_energie_demo/");
        S3RequestSigner signer = new S3RequestSigner(c.accessKey(), c.secretKey(), c.sessionToken());
        String obj = endpoint + "/" + BUCKET + "/t_energie_demo/preuve.txt";
        Map<String, String> copy = Map.of("x-amz-copy-source", BUCKET + "/t_autre/secret.txt");

        Map<String, Integer> got = new LinkedHashMap<>();
        got.put("PUT normal", send(signer, "PUT", obj, Map.of(), "mes donnees"));
        got.put("GET normal", send(signer, "GET", obj, Map.of(), null));
        got.put("PUT + copy-source non signé", send(signer, "PUT", obj, copy, ""));
        got.put("PUT + x-amz-acl public-read non signé", send(signer, "PUT", obj, Map.of("x-amz-acl", "public-read"), "x"));
        got.put("PUT + x-amz-grant-read non signé", send(signer, "PUT", obj,
                Map.of("x-amz-grant-read", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""), "x"));
        got.put("GET t_autre/secret.txt", send(signer, "GET", endpoint + "/" + BUCKET + "/t_autre/secret.txt", Map.of(), null));
        got.put("PUT t_autre/x", send(signer, "PUT", endpoint + "/" + BUCKET + "/t_autre/x.txt", Map.of(), "x"));
        got.put("DELETE t_autre/secret.txt", send(signer, "DELETE", endpoint + "/" + BUCKET + "/t_autre/secret.txt", Map.of(), null));
        String up = warehouse.createMultipartUpload(b -> b.bucket(BUCKET).key("t_energie_demo/mp.bin")).uploadId();
        got.put("UploadPartCopy + copy-source non signé", send(signer, "PUT",
                endpoint + "/" + BUCKET + "/t_energie_demo/mp.bin?partNumber=1&uploadId=" + up, copy, ""));
        got.put("UploadPart normal", send(signer, "PUT",
                endpoint + "/" + BUCKET + "/t_energie_demo/mp.bin?partNumber=2&uploadId=" + up, Map.of(), "part"));
        warehouse.abortMultipartUpload(b -> b.bucket(BUCKET).key("t_energie_demo/mp.bin").uploadId(up));
        got.forEach((k, v) -> System.out.println("RGW " + k + " -> " + v));

        assertThat(got.get("PUT normal")).isEqualTo(200);
        assertThat(got.get("GET normal")).isEqualTo(200);
        assertThat(got.get("UploadPart normal")).isEqualTo(200);
        for (String refused : List.of("PUT + copy-source non signé", "PUT + x-amz-acl public-read non signé",
                "PUT + x-amz-grant-read non signé", "GET t_autre/secret.txt", "PUT t_autre/x", "DELETE t_autre/secret.txt",
                "UploadPartCopy + copy-source non signé")) {
            assertThat(got.get(refused)).as(refused).isEqualTo(403);
        }
        assertThat(warehouse.getObjectAsBytes(b -> b.bucket(BUCKET).key("t_energie_demo/preuve.txt")).asUtf8String()).isEqualTo("mes donnees");
        assertThat(warehouse.getObjectAsBytes(b -> b.bucket(BUCKET).key("t_autre/secret.txt")).asUtf8String()).isEqualTo("DONNEES DU LOCATAIRE B");
    }

    /** Signé par la façade (comme `/v1/aws/s3/sign`), puis le « run » ajoute ses en-têtes non signés. */
    private int send(S3RequestSigner signer, String method, String url, Map<String, String> unsigned, String body) throws Exception {
        Map<String, String> signed = signer.sign(method, URI.create(url), Map.of(), "us-east-1", Instant.now());
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        signed.forEach(b::header);
        unsigned.forEach(b::header);
        return this.http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
