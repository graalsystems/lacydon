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
 * {@code AssumeRole} par le SDK AWS v2, endpoint remplacé ([ADR 0101]) : Ceph RGW (dev, prod) ou MinIO (k3d, poste,
 * installation autonome). AUCUNE reprise dans le SDK — {@link RunStorageCredentials} les borne lui-même — et des
 * délais courts : un STS lent échoue vite plutôt que d'occuper une place du plafond.
 */
public class AwsSdkStsCaller implements StsCaller {

    private final StsClient client;
    /** RGW exige une ARN de rôle ; MinIO n'en veut pas (droits = ceux de l'appelant ∩ la session) : vide = non envoyée. */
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
            // Réseau, délai, réponse illisible : une panne. Jamais le message (il peut citer l'URL signée).
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE, e.getClass().getSimpleName());
        }
    }

    /** 429, 5xx et {@code Throttling}/{@code SlowDown} : panne transitoire ; tout autre 4xx : refus (configuration). */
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
