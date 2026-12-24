package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import org.apache.iceberg.exceptions.ServiceUnavailableException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Per-tenant S3 isolation (ADR 0029 §5): policies, fail CLOSED, signed session token. The
 * behavior against a real RGW is proven by {@code TenantS3IsolationRgwTest}.
 */
class TenantS3IsolationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ENDPOINT = "http://s3.local:8333";
    private final IcebergCatalogs catalogs = new IcebergCatalogs(new IcebergSettings("jdbc:postgresql://pg/iceberg", "u", "p", "graal",
            "s3://graal-iceberg/", ENDPOINT, ENDPOINT, "us-east-1", "AK", "SK", "http://api:8080"));

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @Test
    @DisplayName("session policy: everything under the prefix, bounded list, PutObject on the bucket ARN (RGW multipart)")
    void sessionPolicy() {
        JsonNode p = JSON.readTree(TenantS3Isolation.sessionPolicy("graal-iceberg", "t_energie_demo/"));
        assertThat(p.get("Statement")).hasSize(3);
        assertThat(p.get("Statement").get(0).get("Resource").asString()).isEqualTo("arn:aws:s3:::graal-iceberg/t_energie_demo/*");
        assertThat(p.get("Statement").get(1).get("Condition").get("StringLike").get("s3:prefix").asString()).isEqualTo("t_energie_demo/*");
        assertThat(p.get("Statement").get(2).get("Action").asString()).isEqualTo("s3:PutObject");
        assertThat(p.get("Statement").get(2).get("Resource").asString()).isEqualTo("arn:aws:s3:::graal-iceberg");
        assertThat(p.toString()).doesNotContain("t_energie_demo/*\",\"arn:aws:s3:::graal-iceberg/*");
    }

    @Test
    @DisplayName("bucket policy: Deny copy, non-private ACLs, each grant SEPARATELY, object ACL; never Null or StringNotEquals")
    void bucketPolicy() {
        String raw = TenantS3Isolation.bucketPolicy("graal-iceberg");
        JsonNode p = JSON.readTree(raw);
        assertThat(p.get("Statement")).hasSize(9);
        p.get("Statement").forEach(s -> assertThat(s.get("Effect").asString()).isEqualTo("Deny"));
        // Measured on RGW 19.2: these two forms ALSO refuse normal PUTs.
        assertThat(raw).doesNotContain("\"Null\"").doesNotContain("StringNotEquals");
        assertThat(raw).contains("s3:x-amz-copy-source").contains("public-*").contains("s3:PutObjectAcl");
        for (String g : List.of("read", "write", "read-acp", "write-acp", "full-control")) {
            long n = 0;
            for (JsonNode s : p.get("Statement")) {
                JsonNode like = s.path("Condition").path("StringLike");
                if (like.has("s3:x-amz-grant-" + g)) {
                    assertThat(like.size()).as("one key per declaration (otherwise AND)").isEqualTo(1);
                    n++;
                }
            }
            assertThat(n).as(g).isEqualTo(1);
        }
        // ADR 0087, measure 7: no key with a ".." or "." segment is written, read or erased (Polaris accepts them
        // as locations; the purge at DROP follows the manifests).
        JsonNode dots = p.get("Statement").get(8);
        assertThat(dots.get("Sid").asString()).isEqualTo("GraalDenyDotSegments");
        List<String> actions = new java.util.ArrayList<>();
        dots.get("Action").forEach(a -> actions.add(a.asString()));
        assertThat(actions).containsExactly("s3:PutObject", "s3:GetObject", "s3:DeleteObject");
        assertThat(dots.has("Condition")).isFalse();
        List<String> resources = new java.util.ArrayList<>();
        dots.get("Resource").forEach(r -> resources.add(r.asString()));
        assertThat(resources).containsExactly("arn:aws:s3:::graal-iceberg/*/../*", "arn:aws:s3:::graal-iceberg/../*",
                "arn:aws:s3:::graal-iceberg/*/./*", "arn:aws:s3:::graal-iceberg/./*");
    }

    @Test
    @DisplayName("AssumeRole session name: allowed characters, 64 at most")
    void sessionName() {
        assertThat(TenantS3Isolation.sessionName("t_energie_demo/")).isEqualTo("graal-t_energie_demo-");
        assertThat(TenantS3Isolation.sessionName("prefixe/" + "t_".repeat(40) + "/")).hasSize(64).matches("[\\w+=,.@-]+");
    }

    @Test
    @DisplayName("fail CLOSED: isolation required and not configured → 501; STS down → 503; never the warehouse key")
    void failClosed() {
        Tenant a = tenant("energie-demo");
        IcebergRestHandler required = new IcebergRestHandler(this.catalogs, null, null)
                .withIsolation(new TenantS3Isolation(this.catalogs.settings, "", "graal-iceberg"), true);
        assertThatThrownBy(() -> required.signerFor(a)).isInstanceOf(FeatureDisabledException.class);
        IcebergRestHandler none = new IcebergRestHandler(this.catalogs, null, null).withIsolation(null, true);
        assertThatThrownBy(() -> none.signerFor(a)).isInstanceOf(FeatureDisabledException.class);
        TenantS3Isolation broken = new TenantS3Isolation(this.catalogs.settings, "arn:aws:iam:::role/r", "graal-iceberg") {
            @Override
            public TenantCredentials credentials(String keyPrefix) {
                throw new IllegalStateException("STS unreachable");
            }
        };
        assertThatThrownBy(() -> new IcebergRestHandler(this.catalogs, null, null).withIsolation(broken, true).signerFor(a))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThat(this.handlerWith(broken).error(new ServiceUnavailableException("x")).block().statusCode().value()).isEqualTo(503);
    }

    @Test
    @DisplayName("isolation required: signature with the TENANT's credentials and x-amz-security-token signed")
    void signsWithTenantCredentials() {
        Tenant a = tenant("energie-demo");
        String[] asked = new String[1];
        TenantS3Isolation fake = new TenantS3Isolation(this.catalogs.settings, "arn:aws:iam:::role/r", "graal-iceberg") {
            @Override
            public TenantCredentials credentials(String keyPrefix) {
                asked[0] = keyPrefix;
                return new TenantCredentials("TMPAK", "TMPSK", "SESSION-TOKEN", Instant.now().plusSeconds(3600));
            }
        };
        Map<String, String> h = this.handlerWith(fake).signerFor(a)
                .sign("PUT", URI.create(ENDPOINT + "/graal-iceberg/t_energie_demo/x"), Map.of(), "us-east-1", Instant.now());
        assertThat(asked[0]).isEqualTo("t_energie_demo/");
        assertThat(h.get("Authorization")).contains("Credential=TMPAK/").contains("x-amz-security-token");
        assertThat(h.get("x-amz-security-token")).isEqualTo("SESSION-TOKEN");
        assertThat(h.get("Authorization")).doesNotContain("Credential=AK/");
    }

    private IcebergRestHandler handlerWith(TenantS3Isolation isolation) {
        return new IcebergRestHandler(this.catalogs, null, null).withIsolation(isolation, true);
    }
}
