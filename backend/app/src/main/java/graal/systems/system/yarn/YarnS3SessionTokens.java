package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.reactive.Blocking;
import graal.systems.system.port.BucketKeysPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;

/**
 * The TEMPORARY S3 keys of an external Hadoop client (ADR 0105, lot H11): STS {@code GetSessionToken} signed by
 * the keys of the bridge's bucket. The long-lived keys no longer leave graal-api; the client receives keys of
 * the same scope (the bucket's S3 user), which expire.
 *
 * <ul>
 *   <li>The STS called is the OPERATOR's ({@code graal.yarn.s3-sts-endpoint}), never a bucket's endpoint
 *       (an external bucket names whatever host it wants: graal-api sends nothing there); only a bucket served
 *       by the SAME host is exchanged.</li>
 *   <li>Fails closed: a bucket on another host, an STS that refuses or does not answer → no key (no
 *       {@code graal-s3.env}), never the long-lived keys instead.</li>
 *   <li>Empty ({@code endpoint} not set): the bucket's keys, as before H11.</li>
 *   <li><b>AssumeRole</b> (2026-11-06): with a role ({@code graal.yarn.s3-role-arn}), the temporary keys come
 *   from
 *       an {@code AssumeRole} of the platform's caller ({@code graal-sts}, that of runs, ADR 0101) on this
 *       role, the session policy limiting to the bridge's bucket ONLY (read-write: a Hadoop client uploads its
 *       staging and its output). On the RGW, {@code GetSessionToken} is refused (AccessDenied) for lack of an
 *       IAM {@code sts:GetSessionToken} policy on the bucket's user, measured on dev on 2026-11-06; this mode
 *       no longer depends on the bucket's keys.</li>
 * </ul>
 */
@Slf4j
public class YarnS3SessionTokens {

    static final int MIN_SECONDS = 900;
    static final int MAX_SECONDS = 129_600;

    /** The STS call, replaceable by tests. BLOCKING. */
    @FunctionalInterface
    interface Sts {
        BucketKeysPort.Keys sessionToken(URI endpoint, BucketKeysPort.Keys keys, int seconds);
    }

    /** The AssumeRole of a bucket, replaceable by tests. BLOCKING. */
    @FunctionalInterface
    interface Role {
        BucketKeysPort.Keys assume(String sessionName, String sessionPolicy, int seconds);
    }

    /** S3 bucket name that can be granted (the same pattern as {@code RunStorageScope}). */
    private static final java.util.regex.Pattern BUCKET = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    private final URI endpoint;
    private final int seconds;
    private final Sts sts;
    private Role role;

    public YarnS3SessionTokens(String endpoint, long seconds) {
        this(endpoint, seconds, YarnS3SessionTokens::awsSessionToken);
    }

    /**
     * AssumeRole mode: {@code roleArn} assumed by the caller {@code accessKey}/{@code secretKey} (graal-sts) at the
     * STS {@code endpoint}. Empty (role or keys): GetSessionToken mode, or the bucket's keys.
     */
    public YarnS3SessionTokens withRole(String roleArn, String region, String accessKey, String secretKey) {
        if (this.endpoint == null || StringUtils.isAnyBlank(roleArn, accessKey, secretKey)) {
            return this;
        }
        String arn = roleArn.strip();
        Region r = Region.of(StringUtils.defaultIfBlank(region, "us-east-1"));
        URI sts = this.endpoint;
        return withRole((name, policy, s) -> {
            try (StsClient client = StsClient.builder()
                    .endpointOverride(sts)
                    .region(r)
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                    .httpClient(UrlConnectionHttpClient.create())
                    .build()) {
                Credentials c = client.assumeRole(b -> b.roleArn(arn).roleSessionName(name).durationSeconds(s).policy(policy))
                        .credentials();
                return new BucketKeysPort.Keys(c.accessKeyId(), c.secretAccessKey(), c.sessionToken(), null, null);
            }
        });
    }

    YarnS3SessionTokens withRole(Role role) {
        this.role = role;
        return this;
    }

    /** The session policy: read-write on {@code bucket} only (objects, listing, multipart uploads). */
    static String bucketPolicy(String bucket) {
        if (bucket == null || !BUCKET.matcher(bucket).matches()) {
            throw new IllegalArgumentException("not a S3 bucket name");
        }
        return "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":[\"s3:GetObject\",\"s3:PutObject\",\"s3:DeleteObject\","
                + "\"s3:AbortMultipartUpload\",\"s3:ListMultipartUploadParts\"],\"Resource\":[\"arn:aws:s3:::" + bucket + "/*\"]},"
                + "{\"Effect\":\"Allow\",\"Action\":[\"s3:ListBucket\",\"s3:ListBucketMultipartUploads\","
                + "\"s3:GetBucketLocation\"],\"Resource\":[\"arn:aws:s3:::" + bucket + "\"]}]}";
    }

    /**
     * The keys to hand to the client, AssumeRole mode: limited to the bucket {@code bucket}; empty on refusal or
     * outage (never the long-lived keys instead). {@code keys} is only used for the host check and for the returned
     * endpoint and region.
     */
    public Mono<Optional<BucketKeysPort.Keys>> exchange(Optional<BucketKeysPort.Keys> keys, String bucket, String sessionName) {
        if (this.role == null) {
            return exchange(keys);
        }
        if (keys.isEmpty()) {
            return Mono.just(keys);
        }
        BucketKeysPort.Keys k = keys.get();
        if (!sameHost(k.endpoint())) {
            log.warn("YARN bridge: bucket served by a host other than the operator's STS, no key handed to the client");
            return Mono.just(Optional.empty());
        }
        String policy;
        try {
            policy = bucketPolicy(bucket);
        } catch (IllegalArgumentException e) {
            log.warn("YARN bridge: bucket name cannot be granted, no key handed to the client");
            return Mono.just(Optional.empty());
        }
        String name = StringUtils.left(StringUtils.defaultString(sessionName).replaceAll("[^A-Za-z0-9=,.@_-]", ""), 64);
        return Blocking.call(() -> {
                    BucketKeysPort.Keys t = this.role.assume(StringUtils.defaultIfBlank(name, "graal-yarn-bridge"), policy, this.seconds);
                    return Optional.of(new BucketKeysPort.Keys(t.accessKey(), t.secretKey(), t.sessionToken(), k.endpoint(), k.region()));
                })
                .onErrorResume(e -> {
                    log.warn("YARN bridge: STS AssumeRole failed ({}), no key handed to the client", e.getClass().getName());
                    return Mono.just(Optional.empty());
                });
    }

    YarnS3SessionTokens(String endpoint, long seconds, Sts sts) {
        this.endpoint = StringUtils.isBlank(endpoint) ? null : URI.create(endpoint.strip());
        if (this.endpoint != null && (this.endpoint.getHost() == null
                || !("https".equalsIgnoreCase(this.endpoint.getScheme()) || "http".equalsIgnoreCase(this.endpoint.getScheme())))) {
            throw new IllegalStateException("graal.yarn.s3-sts-endpoint (GRAAL_YARN_S3_STS_ENDPOINT): an http(s)://host[:port] URL");
        }
        if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
            throw new IllegalStateException("graal.yarn.s3-session-seconds (GRAAL_YARN_S3_SESSION_SECONDS): from "
                    + MIN_SECONDS + " to " + MAX_SECONDS + " seconds");
        }
        this.seconds = (int) seconds;
        this.sts = sts;
    }

    public boolean enabled() {
        return this.endpoint != null;
    }

    /** The keys to hand to the client: temporary if the exchange is armed, the bucket's otherwise; empty on refusal. */
    public Mono<Optional<BucketKeysPort.Keys>> exchange(Optional<BucketKeysPort.Keys> keys) {
        if (!enabled() || keys.isEmpty()) {
            return Mono.just(keys);
        }
        BucketKeysPort.Keys k = keys.get();
        if (!sameHost(k.endpoint())) {
            log.warn("YARN bridge: bucket served by a host other than the operator's STS, no key handed to the client");
            return Mono.just(Optional.empty());
        }
        return Blocking.call(() -> Optional.of(this.sts.sessionToken(this.endpoint, k, this.seconds)))
                .onErrorResume(e -> {
                    // By its class only: an SDK message may quote the signed request.
                    log.warn("YARN bridge: STS GetSessionToken failed ({}), no key handed to the client", e.getClass().getName());
                    return Mono.just(Optional.empty());
                });
    }

    boolean sameHost(String bucketEndpoint) {
        if (StringUtils.isBlank(bucketEndpoint)) {
            return false;
        }
        try {
            URI uri = URI.create(bucketEndpoint.contains("://") ? bucketEndpoint.strip() : "https://" + bucketEndpoint.strip());
            return uri.getHost() != null && uri.getHost().toLowerCase(Locale.ROOT).equals(this.endpoint.getHost().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static BucketKeysPort.Keys awsSessionToken(URI endpoint, BucketKeysPort.Keys keys, int seconds) {
        try (StsClient sts = StsClient.builder()
                .endpointOverride(endpoint)
                .region(Region.of(StringUtils.defaultIfBlank(keys.region(), "us-east-1")))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(keys.accessKey(), keys.secretKey())))
                .httpClient(UrlConnectionHttpClient.create())
                .build()) {
            Credentials c = sts.getSessionToken(b -> b.durationSeconds(seconds)).credentials();
            return new BucketKeysPort.Keys(c.accessKeyId(), c.secretAccessKey(), c.sessionToken(), keys.endpoint(), keys.region());
        }
    }
}
