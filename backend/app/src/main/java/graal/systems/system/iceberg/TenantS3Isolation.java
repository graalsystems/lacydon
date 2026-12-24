package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The per-tenant S3 isolation of the Iceberg facade (ADR 0029 §5, ADR 0021 D-O9), measured on a real
 * Ceph RGW 19.2 on 2026-10-02: RGW ACCEPTS the unsigned {@code x-amz-*} headers that a run adds to
 * a request signed by the facade. Signed with the key of the whole warehouse, a request
 * {@code PUT …/t_a/x} + {@code x-amz-copy-source: …/t_b/secret} copied another tenant's data;
 * {@code x-amz-acl: public-read} made an object public.
 *
 * <p>Two protections, because neither is enough alone (measured):</p>
 * <ol>
 *   <li><strong>Per-tenant STS credentials</strong>: each signature is made with temporary
 *       {@code AssumeRole} credentials whose <em>session policy</em> bounds
 *       everything to the {@code t_<tenant>/} prefix. A copy from another prefix (PUT or
 *       UploadPartCopy) requires READING the source: refused (403). Reading, writing, deleting and
 *       listing outside the prefix too.</li>
 *   <li><strong>Bucket policy</strong>: RGW does not refuse, under STS, an unsigned {@code x-amz-acl} or
 *       {@code x-amz-grant-*} on the tenant's prefix. {@code Deny} statements on these condition
 *       keys close them. Forms verified on RGW: {@code StringLike "*"} and the list of non-private canned
 *       ACLs — {@code Null: false} and {@code StringNotEquals "private"} ALSO refuse
 *       normal PUTs.</li>
 * </ol>
 */
@Slf4j
public class TenantS3Isolation {

    /** Temporary credentials of a tenant. */
    public record TenantCredentials(String accessKey, String secretKey, String sessionToken, Instant expiration) {
    }

    static final Duration SESSION = Duration.ofHours(1);
    static final Duration RENEW_BEFORE = Duration.ofMinutes(5);
    static final Duration POLICY_RECHECK = Duration.ofHours(1);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final IcebergSettings settings;
    private final String roleArn;
    private final String bucket;
    private final Map<String, TenantCredentials> cache = new ConcurrentHashMap<>();
    private volatile Instant policyEnsuredAt;
    private volatile StsClient sts;
    private volatile S3Client s3;

    public TenantS3Isolation(IcebergSettings settings, String roleArn, String bucket) {
        this.settings = settings;
        this.roleArn = roleArn;
        this.bucket = bucket;
    }

    public boolean configured() {
        return this.roleArn != null && !this.roleArn.isBlank();
    }

    /**
     * The credentials of the tenant whose key prefix is {@code keyPrefix}
     * ({@code [<warehouse prefix>/]t_<tenant>/}), cached until 5 minutes before expiry.
     * BLOCKING: called on an elastic thread (signing already is).
     */
    public TenantCredentials credentials(String keyPrefix) {
        ensureBucketPolicy();
        TenantCredentials c = this.cache.get(keyPrefix);
        if (c != null && Instant.now().isBefore(c.expiration().minus(RENEW_BEFORE))) {
            return c;
        }
        AssumeRoleResponse r = sts().assumeRole(b -> b
                .roleArn(this.roleArn)
                .roleSessionName(sessionName(keyPrefix))
                .durationSeconds((int) SESSION.toSeconds())
                .policy(sessionPolicy(this.bucket, keyPrefix)));
        c = new TenantCredentials(r.credentials().accessKeyId(), r.credentials().secretAccessKey(),
                r.credentials().sessionToken(), r.credentials().expiration());
        this.cache.put(keyPrefix, c);
        return c;
    }

    /** The bucket policy set (and checked again every hour) before any signing. */
    void ensureBucketPolicy() {
        Instant at = this.policyEnsuredAt;
        if (at != null && Instant.now().isBefore(at.plus(POLICY_RECHECK))) {
            return;
        }
        synchronized (this) {
            if (this.policyEnsuredAt != null && Instant.now().isBefore(this.policyEnsuredAt.plus(POLICY_RECHECK))) {
                return;
            }
            s3().putBucketPolicy(b -> b.bucket(this.bucket).policy(bucketPolicy(this.bucket)));
            this.policyEnsuredAt = Instant.now();
            log.info("Iceberg facade: bucket policy {} set (copy, ACL and grants refused)", this.bucket);
        }
    }

    /** {@code [\w+=,.@-]}, 2 to 64 characters (AssumeRole constraint). */
    static String sessionName(String keyPrefix) {
        String s = ("graal-" + keyPrefix).replaceAll("[^\\w+=,.@-]", "-");
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    /**
     * The SESSION policy: everything under the prefix, the list bounded to the prefix, and
     * {@code s3:PutObject} on the bucket ARN — RGW 19.2 evaluates {@code CreateMultipartUpload} on the
     * bucket (measured: without this line, multipart writes are refused; with it, an initiation
     * towards another prefix goes through but its parts and completion are refused, and the facade
     * guard only signs under the prefix anyway).
     */
    static String sessionPolicy(String bucket, String keyPrefix) {
        List<Object> st = new ArrayList<>();
        st.add(Map.of("Effect", "Allow", "Action", "s3:*", "Resource", "arn:aws:s3:::" + bucket + "/" + keyPrefix + "*"));
        st.add(Map.of("Effect", "Allow", "Action", "s3:ListBucket", "Resource", "arn:aws:s3:::" + bucket,
                "Condition", Map.of("StringLike", Map.of("s3:prefix", keyPrefix + "*"))));
        st.add(Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", "arn:aws:s3:::" + bucket));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("Version", "2012-10-17");
        p.put("Statement", st);
        return JSON.writeValueAsString(p);
    }

    /**
     * The BUCKET policy: refusal of copies, non-private ACLs, object grants and ACLs, and
     * of any write, read or delete of a key with a {@code ..} or {@code .} segment (ADR 0087, measurement 7:
     * Polaris accepts a table at {@code t_a/../t_b/x}; RGW treats the key literally, without effect on B —
     * we make these keys unusable, double defense, including for the purge on DROP that follows the manifests).
     */
    static String bucketPolicy(String bucket) {
        String objects = "arn:aws:s3:::" + bucket + "/*";
        List<Object> st = new ArrayList<>();
        st.add(deny("GraalDenyCopy", "s3:PutObject", objects, Map.of("StringLike", Map.of("s3:x-amz-copy-source", "*"))));
        st.add(deny("GraalDenyCannedAcl", "s3:PutObject", objects, Map.of("StringLike", Map.of("s3:x-amz-acl",
                List.of("public-*", "authenticated-read", "aws-exec-read", "bucket-owner-*", "log-delivery-write")))));
        for (String grant : List.of("read", "write", "read-acp", "write-acp", "full-control")) {
            // One statement PER key: several keys in the same condition combine with AND.
            st.add(deny("GraalDenyGrant" + grant.replace("-", ""), "s3:PutObject", objects,
                    Map.of("StringLike", Map.of("s3:x-amz-grant-" + grant, "*"))));
        }
        st.add(deny("GraalDenyObjectAcl", List.of("s3:PutObjectAcl", "s3:PutObjectVersionAcl"), objects, null));
        String b = "arn:aws:s3:::" + bucket + "/";
        st.add(deny("GraalDenyDotSegments", List.of("s3:PutObject", "s3:GetObject", "s3:DeleteObject"), List.of(b + "*/../*", b + "../*", b + "*/./*", b + "./*"), null));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("Version", "2012-10-17");
        p.put("Statement", st);
        return JSON.writeValueAsString(p);
    }

    private static Map<String, Object> deny(String sid, Object action, Object resource, Map<String, Object> condition) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("Sid", sid);
        d.put("Effect", "Deny");
        d.put("Principal", "*");
        d.put("Action", action);
        d.put("Resource", resource);
        if (condition != null) {
            d.put("Condition", condition);
        }
        return d;
    }

    private StsClient sts() {
        if (this.sts == null) {
            this.sts = StsClient.builder()
                    .endpointOverride(URI.create(this.settings.s3Endpoint()))
                    .region(Region.of(this.settings.s3Region()))
                    .credentialsProvider(warehouseCredentials())
                    .httpClient(UrlConnectionHttpClient.create())
                    .build();
        }
        return this.sts;
    }

    private S3Client s3() {
        if (this.s3 == null) {
            this.s3 = S3Client.builder()
                    .endpointOverride(URI.create(this.settings.s3Endpoint()))
                    .region(Region.of(this.settings.s3Region()))
                    .credentialsProvider(warehouseCredentials())
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .httpClient(UrlConnectionHttpClient.create())
                    .build();
        }
        return this.s3;
    }

    private StaticCredentialsProvider warehouseCredentials() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(this.settings.s3AccessKey(), this.settings.s3SecretKey()));
    }
}
