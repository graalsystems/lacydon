package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The guards of the Iceberg REST facade (ADR 0029): namespace, locations, signed S3 requests.
 */
class IcebergRestHandlerTest {

    private static final String ENDPOINT = "http://s3.local:8333";

    private final IcebergRestHandler handler = new IcebergRestHandler(
            new IcebergCatalogs(new IcebergSettings("jdbc:postgresql://pg/iceberg", "u", "p", "graal",
                    "s3://graal-iceberg/", ENDPOINT, ENDPOINT, "us-east-1", "AK", "SK", "http://api:8080")),
            null, null);

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @Test
    @DisplayName("a tenant reaches ONLY its namespace t_<tenant>")
    void namespaceIsolation() {
        Tenant a = tenant("energie-demo");
        assertThatCode(() -> IcebergRestHandler.guardNamespace(a, Namespace.of("t_energie_demo"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> IcebergRestHandler.guardNamespace(a, Namespace.of("t_other"))).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> IcebergRestHandler.guardNamespace(a, Namespace.of("t_energie_demo", "x"))).isInstanceOf(ForbiddenException.class);
        // Read (existence probe) outside the namespace: 404, like an absent namespace — Flink (Calcite)
        // probes "graal" while resolving graal.t_x.t, and a 403 made the query fail (catalog lot 0).
        assertThatThrownBy(() -> IcebergRestHandler.guardProbedNamespace(a, Namespace.of("graal")))
                .isInstanceOf(org.apache.iceberg.exceptions.NoSuchNamespaceException.class);
        assertThatThrownBy(() -> IcebergRestHandler.guardProbedNamespace(a, Namespace.of("t_other")))
                .isInstanceOf(org.apache.iceberg.exceptions.NoSuchNamespaceException.class);
        assertThatCode(() -> IcebergRestHandler.guardProbedNamespace(a, Namespace.of("t_energie_demo"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a table or data location outside the tenant prefix is refused")
    void locations() {
        Tenant a = tenant("energie-demo");
        assertThatCode(() -> this.handler.guardLocation(a, "s3://graal-iceberg/t_energie_demo/tbl-1/data/x.parquet")).doesNotThrowAnyException();
        assertThatCode(() -> this.handler.guardLocation(a, "s3a://graal-iceberg/t_energie_demo/tbl")).doesNotThrowAnyException();
        for (String outside : List.of("s3://graal-iceberg/t_other/tbl/data/x.parquet",
                "s3://graal-iceberg/t_energie_demo_bis/tbl",
                "s3://other-bucket/t_energie_demo/tbl",
                "s3://graal-iceberg/t_energie_demo/../t_other/x")) {
            assertThatThrownBy(() -> this.handler.guardLocation(a, outside)).as(outside).isInstanceOf(ForbiddenException.class);
        }
    }

    @Test
    @DisplayName("remote signing only targets the tenant's bucket and prefix")
    void signScope() {
        Tenant a = tenant("energie-demo");
        assertThatCode(() -> this.handler.guardS3Request(a, "GET", URI.create(ENDPOINT + "/graal-iceberg/t_energie_demo/t/metadata/v1.json"), Map.of())).doesNotThrowAnyException();
        assertThatCode(() -> this.handler.guardS3Request(a, "PUT", URI.create("http://graal-iceberg.s3.local:8333/t_energie_demo/t/data/x.parquet"), Map.of())).doesNotThrowAnyException();
        assertThatCode(() -> this.handler.guardS3Request(a, "GET", URI.create(ENDPOINT + "/graal-iceberg?list-type=2&prefix=t_energie_demo%2Ft%2F"), Map.of())).doesNotThrowAnyException();
        for (String[] refused : new String[][]{
                {"GET", ENDPOINT + "/graal-iceberg/t_other/t/metadata/v1.json"},
                {"GET", ENDPOINT + "/energie-demo/raw/x.csv"},
                {"GET", "http://elsewhere:9000/graal-iceberg/t_energie_demo/x"},
                {"GET", ENDPOINT + "/graal-iceberg?list-type=2&prefix=t_"},
                {"POST", ENDPOINT + "/graal-iceberg?delete"},
                {"GET", ENDPOINT + "/graal-iceberg/t_energie_demo/../t_other/x"},
                {"GET", ENDPOINT + "/graal-iceberg/t_energie_demo/%2E%2E/t_other/x"}}) {
            assertThatThrownBy(() -> this.handler.guardS3Request(a, refused[0], URI.create(refused[1]), Map.of()))
                    .as(refused[1]).isInstanceOf(ForbiddenException.class);
        }
    }

    @Test
    @DisplayName("2026-10-02 review: headers, subresources, methods and parameters not on the allowlist refused")
    void signRefusesWhatThePathDoesNotShow() {
        Tenant a = tenant("energie-demo");
        String obj = ENDPOINT + "/graal-iceberg/t_energie_demo/t/data/x.parquet";
        // Copy from another tenant, ACLs and permissions, website, tags, locking: 403.
        for (String header : List.of("x-amz-copy-source", "X-Amz-Copy-Source-Range", "x-amz-acl", "x-amz-grant-read",
                "x-amz-grant-full-control", "x-amz-website-redirect-location", "x-amz-tagging", "x-amz-object-lock-mode",
                "x-amz-bypass-governance-retention")) {
            assertThatThrownBy(() -> this.handler.guardS3Request(a, "PUT", URI.create(obj), Map.of(header, List.of("graal-iceberg/t_other/t/data/y.parquet"))))
                    .as(header).isInstanceOf(ForbiddenException.class);
        }
        // Unknown sub-resources and parameters on an object: 403.
        for (String q : List.of("acl", "policy", "tagging", "retention", "legal-hold", "torrent", "restore", "select&select-type=2", "attributes")) {
            for (String method : List.of("GET", "PUT", "DELETE")) {
                assertThatThrownBy(() -> this.handler.guardS3Request(a, method, URI.create(obj + "?" + q), Map.of()))
                        .as(method + " ?" + q).isInstanceOf(ForbiddenException.class);
            }
        }
        // Methods outside the list, POST outside multipart upload: 403.
        for (String method : List.of("PATCH", "OPTIONS", "COPY", "TRACE")) {
            assertThatThrownBy(() -> this.handler.guardS3Request(a, method, URI.create(obj), Map.of())).as(method).isInstanceOf(ForbiddenException.class);
        }
        assertThatThrownBy(() -> this.handler.guardS3Request(a, "POST", URI.create(obj), Map.of())).isInstanceOf(ForbiddenException.class);
        assertThatCode(() -> this.handler.guardS3Request(a, "POST", URI.create(obj + "?uploads"), Map.of())).doesNotThrowAnyException();
        assertThatCode(() -> this.handler.guardS3Request(a, "POST", URI.create(obj + "?uploadId=abc"), Map.of())).doesNotThrowAnyException();
        assertThatCode(() -> this.handler.guardS3Request(a, "PUT", URI.create(obj + "?partNumber=2&uploadId=abc"),
                Map.of("Content-Type", List.of("application/octet-stream"), "x-amz-checksum-crc32", List.of("AAAA")))).doesNotThrowAnyException();
        // Bucket: list only, list parameters only, none duplicated.
        String list = ENDPOINT + "/graal-iceberg?list-type=2&prefix=t_energie_demo%2Ft%2F";
        assertThatThrownBy(() -> this.handler.guardS3Request(a, "GET", URI.create(list + "&acl"), Map.of())).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> this.handler.guardS3Request(a, "GET", URI.create(ENDPOINT + "/graal-iceberg?policy"), Map.of())).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> this.handler.guardS3Request(a, "GET", URI.create(list + "&prefix=t_other%2F"), Map.of()))
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class);
        assertThatThrownBy(() -> this.handler.guardS3Request(a, "GET", URI.create(obj + "?versionId=1&versionId=2"), Map.of()))
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class);
    }

    @Test
    @DisplayName("sign: only graal-api writes the metadata file of a table; a client reads it, and deletes it with its table")
    void signsNoWriteOfAMetadataFile() {
        Tenant a = tenant("energie-demo");
        String folder = ENDPOINT + "/graal-iceberg/t_energie_demo/t/metadata/";
        for (String name : List.of("00001-u.metadata.json", "00001-u.gz.metadata.json", "v1.metadata.json.gz", "00001-u%2Emetadata%2Ejson")) {
            for (String[] write : new String[][]{{"PUT", ""}, {"put", ""}, {"POST", "?uploads"}, {"PUT", "?partNumber=1&uploadId=x"}, {"POST", "?uploadId=x"}}) {
                assertThatThrownBy(() -> this.handler.guardS3Request(a, write[0], URI.create(folder + name + write[1]), Map.of()))
                        .as(write[0] + " " + name + write[1]).isInstanceOf(ForbiddenException.class).hasMessageContaining("metadata file");
            }
            for (String method : List.of("GET", "HEAD", "DELETE")) {
                assertThatCode(() -> this.handler.guardS3Request(a, method, URI.create(folder + name), Map.of())).as(method).doesNotThrowAnyException();
            }
        }
        for (String name : List.of("snap-1-1-u.avro", "u-m0.avro", "1-u.stats")) {
            assertThatCode(() -> this.handler.guardS3Request(a, "PUT", URI.create(folder + name), Map.of())).as(name).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("the signer only signs the allowlist of headers, never x-amz-copy-source or x-amz-acl")
    void signerSignsOnlyTheAllowList() {
        S3RequestSigner signer = new S3RequestSigner("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");
        Map<String, String> h = signer.sign("PUT", URI.create("http://s3.local:8333/graal-iceberg/t_x/a.parquet"),
                Map.of("x-amz-copy-source", List.of("graal-iceberg/t_y/b"), "x-amz-acl", List.of("public-read"),
                        "x-amz-meta-x", List.of("1"), "Content-Type", List.of("application/octet-stream"),
                        "x-amz-checksum-crc32", List.of("AAAA"), "Range", List.of("bytes=0-1")),
                "us-east-1", Instant.parse("2026-10-02T10:00:00Z"));
        assertThat(h.get("Authorization")).contains("SignedHeaders=content-type;host;range;x-amz-checksum-crc32;x-amz-content-sha256;x-amz-date,");
    }

    @Test
    @DisplayName("GetObject of the Java SDK v2 (S3FileIO of Spark and Flink): x-amz-te is signed with range (catalog lot 0)")
    void javaSdkGetObjectSignsTheTrailingChecksumHeader() {
        S3RequestSigner signer = new S3RequestSigner("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");
        // Headers recorded on k3d (tcpdump in front of SeaweedFS, 2026-10-19), Iceberg 1.11.0 + aws-sdk-java 2.55.10.
        Map<String, String> h = signer.sign("GET", URI.create("http://host.k3d.internal:8333/graal-iceberg/t_x/t/metadata/snap-1.avro"),
                Map.of("amz-sdk-invocation-id", List.of("0ac048d2"), "amz-sdk-request", List.of("attempt=1; max=6"),
                        "Range", List.of("bytes=0-"), "User-Agent", List.of("s3fileio aws-sdk-java/2.55.10"),
                        "x-amz-te", List.of("append-md5")),
                "us-east-1", Instant.parse("2026-10-19T15:17:26Z"));
        assertThat(h.get("Authorization")).contains("SignedHeaders=host;range;x-amz-content-sha256;x-amz-date;x-amz-te,");
        // HEAD too, and the name whatever its case.
        assertThat(signer.sign("HEAD", URI.create("http://s3.local:8333/graal-iceberg/t_x/a.parquet"),
                Map.of("X-Amz-Te", List.of("append-md5")), "us-east-1", Instant.parse("2026-10-19T15:17:26Z")).get("Authorization"))
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date;x-amz-te,");
    }

    @Test
    @DisplayName("x-amz-te: signed only with append-md5, and only on GET or HEAD (2026-10-20 review)")
    void trailingChecksumHeaderIsSignedOnlyForReadsWithAppendMd5() {
        S3RequestSigner signer = new S3RequestSigner("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");
        URI object = URI.create("http://s3.local:8333/graal-iceberg/t_x/a.parquet");
        Instant now = Instant.parse("2026-10-20T10:00:00Z");
        for (String method : List.of("PUT", "POST", "DELETE")) {
            assertThatThrownBy(() -> signer.sign(method, object, Map.of("x-amz-te", List.of("append-md5")), "us-east-1", now))
                    .as(method).isInstanceOf(ForbiddenException.class).hasMessageContaining("x-amz-te");
        }
        for (List<String> value : List.of(List.of("gzip"), List.of("append-md5", "gzip"), List.of(""), List.of("APPEND-MD5"))) {
            assertThatThrownBy(() -> signer.sign("GET", object, Map.of("x-amz-te", value), "us-east-1", now))
                    .as(String.valueOf(value)).isInstanceOf(ForbiddenException.class);
        }
        // Without x-amz-te, a write is still signed.
        assertThatCode(() -> signer.sign("PUT", object, Map.of("Content-Type", List.of("application/octet-stream")), "us-east-1", now))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a signed header name outside [a-z0-9-] is refused, x-amz-checksum-* included (2026-10-20 review)")
    void signedHeaderNamesStayInTheirAlphabet() {
        S3RequestSigner signer = new S3RequestSigner("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");
        URI object = URI.create("http://s3.local:8333/graal-iceberg/t_x/a.parquet");
        Instant now = Instant.parse("2026-10-20T10:00:00Z");
        // A line break or a ":" in the name would forge another line of the canonical request.
        for (String name : List.of("x-amz-checksum-crc32\nx-amz-copy-source", "x-amz-checksum-crc32:x", "x-amz-checksum-a b",
                "x-amz-checksum-crc32_", "x-amz-checksum-é", "x-amz-checksum-İ")) {
            assertThatThrownBy(() -> signer.sign("PUT", object, Map.of(name, List.of("AAAA")), "us-east-1", now))
                    .as(name).isInstanceOf(ForbiddenException.class).hasMessageContaining("[a-z0-9-]");
        }
        // The admitted names, in uppercase as the SDK writes them, pass.
        assertThat(signer.sign("PUT", object, Map.of("X-Amz-Checksum-CRC32C", List.of("AAAA"), "X-Amz-Sdk-Checksum-Algorithm", List.of("CRC32C")),
                "us-east-1", now).get("Authorization"))
                .contains("SignedHeaders=host;x-amz-checksum-crc32c;x-amz-content-sha256;x-amz-date;x-amz-sdk-checksum-algorithm,");
        // A header outside the allowlist is not signed, whatever its name: it is not refused.
        assertThat(signer.sign("GET", object, Map.of("User-Agent", List.of("s3fileio")), "us-east-1", now).get("Authorization"))
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date,");
    }

    @Test
    @DisplayName("namespace location and statistics files outside the prefix: refused (point 11)")
    void namespaceLocationAndStatistics() {
        Tenant a = tenant("energie-demo");
        assertThatThrownBy(() -> this.handler.guardNamespaceCreation(a, org.apache.iceberg.rest.requests.CreateNamespaceRequest.builder()
                .withNamespace(Namespace.of("t_energie_demo")).setProperties(new java.util.HashMap<>(Map.of("location", "s3://graal-iceberg/t_other/"))).build()))
                .isInstanceOf(ForbiddenException.class);
        assertThatCode(() -> this.handler.guardNamespaceCreation(a, org.apache.iceberg.rest.requests.CreateNamespaceRequest.builder()
                .withNamespace(Namespace.of("t_energie_demo")).setProperties(new java.util.HashMap<>(Map.of("location", "s3://graal-iceberg/t_energie_demo/"))).build()))
                .doesNotThrowAnyException();
        org.apache.iceberg.StatisticsFile outside = new org.apache.iceberg.GenericStatisticsFile(1L,
                "s3://graal-iceberg/t_other/t/metadata/stats.puffin", 10L, 10L, List.of());
        org.apache.iceberg.StatisticsFile inside = new org.apache.iceberg.GenericStatisticsFile(1L,
                "s3://graal-iceberg/t_energie_demo/t/metadata/stats.puffin", 10L, 10L, List.of());
        assertThatThrownBy(() -> this.handler.guardUpdates(a, null, List.of(new org.apache.iceberg.MetadataUpdate.SetStatistics(outside))))
                .isInstanceOf(ForbiddenException.class);
        assertThatCode(() -> this.handler.guardUpdates(a, null, List.of(new org.apache.iceberg.MetadataUpdate.SetStatistics(inside))))
                .doesNotThrowAnyException();
        org.apache.iceberg.PartitionStatisticsFile partOutside = org.apache.iceberg.ImmutableGenericPartitionStatisticsFile.builder()
                .snapshotId(1L).path("s3://graal-iceberg/t_other/t/metadata/p.parquet").fileSizeInBytes(10L).build();
        assertThatThrownBy(() -> this.handler.guardUpdates(a, null, List.of(new org.apache.iceberg.MetadataUpdate.SetPartitionStatistics(partOutside))))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    @DisplayName("debt 50: another scheme, another port or credentials in the URI → refused")
    void signRefusesOtherSchemeOrPort() {
        Tenant a = tenant("energie-demo");
        assertThatCode(() -> this.handler.guardS3Request(a, "GET", URI.create("http://s3.local:8333/graal-iceberg/t_energie_demo/x"), Map.of()))
                .doesNotThrowAnyException();
        for (String u : List.of("https://s3.local:8333/graal-iceberg/t_energie_demo/x", "http://s3.local:9000/graal-iceberg/t_energie_demo/x",
                "http://s3.local/graal-iceberg/t_energie_demo/x", "http://user:pw@s3.local:8333/graal-iceberg/t_energie_demo/x")) {
            assertThatThrownBy(() -> this.handler.guardS3Request(a, "GET", URI.create(u), Map.of())).as(u).isInstanceOf(ForbiddenException.class);
        }
        assertThat(IcebergRestHandler.effectivePort(URI.create("https://h/x"))).isEqualTo(443);
        assertThat(IcebergRestHandler.effectivePort(URI.create("http://h/x"))).isEqualTo(80);
    }

    @Test
    @DisplayName("debt 49: reading the manifests of a commit is bounded")
    void commitCheckIsBounded() {
        org.apache.iceberg.Snapshot snapshot = org.mockito.Mockito.mock(org.apache.iceberg.Snapshot.class);
        org.apache.iceberg.ManifestFile manifest = org.mockito.Mockito.mock(org.apache.iceberg.ManifestFile.class);
        org.mockito.Mockito.when(snapshot.allManifests(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Collections.nCopies(IcebergRestHandler.MAX_MANIFESTS_PER_COMMIT + 1, manifest));
        assertThatThrownBy(() -> this.handler.guardUpdates(tenant("energie-demo"), null,
                List.of(new org.apache.iceberg.MetadataUpdate.AddSnapshot(snapshot))))
                .isInstanceOf(org.apache.iceberg.exceptions.BadRequestException.class)
                .hasMessageContaining("manifests");
        assertThat(IcebergRestHandler.MAX_COMMIT_CHECK).isLessThanOrEqualTo(java.time.Duration.ofMinutes(2));
    }

    @Test
    @DisplayName("debt 43: an unknown tenant returns the same 403 as a refusal, never 'unknown' or 404")
    void unknownTenantIsAUniformRefusal() {
        graal.systems.system.port.TenantManagerInputPort tenants = org.mockito.Mockito.mock(graal.systems.system.port.TenantManagerInputPort.class);
        org.mockito.Mockito.when(tenants.findTenantById("unknown")).thenReturn(reactor.core.publisher.Mono.empty());
        IcebergRestHandler h = new IcebergRestHandler(new IcebergCatalogs(new IcebergSettings("jdbc:postgresql://pg/iceberg", "u", "p", "graal",
                "s3://graal-iceberg/", ENDPOINT, ENDPOINT, "us-east-1", "AK", "SK", "http://api:8080")), null, tenants);
        org.springframework.mock.web.reactive.function.server.MockServerRequest request =
                org.springframework.mock.web.reactive.function.server.MockServerRequest.builder()
                        .pathVariable("tenant_id", "unknown").build();
        org.springframework.web.reactive.function.server.ServerResponse r = h.listNamespaces(request).block();
        assertThat(r.statusCode().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("the configuration returned to the client carries remote signing, never a key")
    void ioProperties() {
        Map<String, String> p = this.handler.ioProperties(tenant("energie-demo"));
        assertThat(p).containsEntry("s3.signer", "S3V4RestSigner")
                .containsEntry("s3.signer.uri", "http://api:8080/iceberg/energie-demo")
                .containsEntry("signer.uri", "http://api:8080/iceberg/energie-demo")
                .containsEntry("signer.endpoint", "v1/aws/s3/sign")
                .containsEntry("s3.remote-signing-enabled", "true");
        assertThat(p.keySet()).noneMatch(k -> k.contains("access-key") || k.contains("secret"));
        assertThat(p.values()).doesNotContain("AK", "SK");
    }

    @Test
    @DisplayName("SigV4: headers returned, deterministic signature, unsigned body")
    void sigV4() {
        S3RequestSigner signer = new S3RequestSigner("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");
        Instant now = Instant.parse("2026-10-02T10:00:00Z");
        Map<String, String> h1 = signer.sign("GET", URI.create("http://s3.local:8333/graal-iceberg/t_x/a%20b.json?versionId=1&a=2"),
                Map.of("User-Agent", List.of("x")), "us-east-1", now);
        Map<String, String> h2 = signer.sign("GET", URI.create("http://s3.local:8333/graal-iceberg/t_x/a%20b.json?a=2&versionId=1"),
                Map.of(), "us-east-1", now);
        assertThat(h1.get("x-amz-content-sha256")).isEqualTo("UNSIGNED-PAYLOAD");
        assertThat(h1.get("x-amz-date")).isEqualTo("20261002T100000Z");
        assertThat(h1.get("Authorization")).startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261002/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=");
        // The order of query parameters and non x-amz headers do not change the signature.
        assertThat(h1.get("Authorization")).isEqualTo(h2.get("Authorization"));
        assertThat(S3RequestSigner.canonicalQuery("b=2&a=1&c")).isEqualTo("a=1&b=2&c=");
        assertThat(S3RequestSigner.host(URI.create("http://h:80/x"))).isEqualTo("h");
    }

    @Test
    @DisplayName("the tenant is read from the path /iceberg/<tenant>/v1/...")
    void tenantFromPath() {
        assertThat(IcebergRestConfig.IcebergTenantHeaderFilter.tenantOf("/iceberg/energie-demo/v1/config")).isEqualTo("energie-demo");
        assertThat(IcebergRestConfig.IcebergTenantHeaderFilter.tenantOf("/api/v1/x")).isNull();
        assertThat(IcebergRestConfig.IcebergTenantHeaderFilter.tenantOf("/iceberg/")).isNull();
    }
}
