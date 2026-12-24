package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;

import java.net.URI;
import java.time.Duration;

/**
 * {@code AssumeRole} through the AWS SDK v2, endpoint overridden ([ADR 0101]): Ceph RGW (dev, prod) or MinIO
 * (k3d,
 * workstation, standalone installation). NO retry in the SDK — {@link RunStorageCredentials} bounds them itself
 * — and
 * short timeouts: a slow STS fails fast rather than occupying a slot under the ceiling.
 */
public class AwsSdkStsCaller implements StsCaller {

    private final StsClient client;
    /** RGW requires a role ARN; MinIO wants none (permissions = the caller's ∩ the session): empty = not sent. */
    private final String roleArn;

    public AwsSdkStsCaller(StsSettings settings) {
        this.roleArn = settings.roleArn() == null || settings.roleArn().isBlank() ? null : settings.roleArn().trim();
        this.client = StsClient.builder()
                .endpointOverride(URI.create(settings.endpoint()))
                .region(Region.of(settings.region() == null || settings.region().isBlank() ? "us-east-1" : settings.region()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())))
                .httpClient(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(3))
                        .socketTimeout(Duration.ofSeconds(10))
                        .build())
                .overrideConfiguration(o -> o.retryStrategy(AwsRetryStrategy.doNotRetry())
                        .apiCallTimeout(Duration.ofSeconds(15)))
                .build();
    }

    @Override
    public TemporaryCredentials assumeRole(String sessionName, String sessionPolicy, int durationSeconds) {
        try {
            AssumeRoleResponse r = this.client.assumeRole(b -> b.roleArn(this.roleArn).roleSessionName(sessionName)
                    .durationSeconds(durationSeconds).policy(sessionPolicy));
            return new TemporaryCredentials(r.credentials().accessKeyId(), r.credentials().secretAccessKey(),
                    r.credentials().sessionToken(), r.credentials().expiration());
        } catch (AwsServiceException e) {
            throw classify(e.statusCode(), e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode());
        } catch (SdkException e) {
            // Network, timeout, unreadable response: an outage. Never the message (it may quote the signed URL).
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE, e.getClass().getSimpleName());
        }
    }

    /** 429, 5xx and {@code Throttling}/{@code SlowDown}: transient outage; any other 4xx: refusal (configuration). */
    static RunStorageCredentialsException classify(int status, String code) {
        if (status == 429 || "Throttling".equals(code) || "SlowDown".equals(code)) {
            return new RunStorageCredentialsException(RunStorageCredentialsException.Reason.THROTTLED, "the STS throttles (" + status + ")");
        }
        if (status >= 500) {
            return new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE, "the STS answered " + status);
        }
        return new RunStorageCredentialsException(RunStorageCredentialsException.Reason.DENIED,
                "the STS refused AssumeRole (" + status + (code == null ? "" : " " + code) + ")");
    }
}
