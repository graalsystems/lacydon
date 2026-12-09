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
 * Les clés S3 TEMPORAIRES d'un client Hadoop externe (ADR 0105, lot H11) : STS {@code GetSessionToken} signé par les
 * clés du bucket du pont. Les clés durables ne quittent plus graal-api ; le client reçoit des clés de même portée
 * (l'utilisateur S3 du bucket), qui expirent.
 *
 * <ul>
 *   <li>Le STS appelé est celui de l'EXPLOITANT ({@code graal.yarn.s3-sts-endpoint}), jamais l'endpoint d'un bucket
 *       (un bucket externe nomme l'hôte qu'il veut : graal-api n'y envoie rien) ; seul un bucket servi par le MÊME hôte
 *       est échangé.</li>
 *   <li>Fermé sur échec : un bucket d'un autre hôte, un STS qui refuse ou ne répond pas → aucune clé (pas de
 *       {@code graal-s3.env}), jamais les clés durables à la place.</li>
 *   <li>Vide ({@code endpoint} non posé) : les clés du bucket, comme avant H11.</li>
 *   <li><b>AssumeRole</b> (2026-11-06) : avec un rôle ({@code graal.yarn.s3-role-arn}), les clés temporaires viennent
 *       d'un {@code AssumeRole} de l'appelant de la plateforme ({@code graal-sts}, celui des runs, ADR 0101) sur ce
 *       rôle, la politique de session bornant au SEUL bucket du pont (lecture-écriture : un client Hadoop dépose son
 *       staging et sa sortie). Sur le RGW, {@code GetSessionToken} est refusé (AccessDenied) faute d'une politique IAM
 *       {@code sts:GetSessionToken} sur l'utilisateur du bucket, mesuré sur dev le 2026-11-06 ; ce mode ne dépend
 *       plus des clés du bucket.</li>
 * </ul>
 */
@Slf4j
public class YarnS3SessionTokens {

    static final int MIN_SECONDS = 900;
    static final int MAX_SECONDS = 129_600;

    /** L'appel STS, remplaçable par les tests. BLOQUANT. */
    @FunctionalInterface
    interface Sts {
        BucketKeysPort.Keys sessionToken(URI endpoint, BucketKeysPort.Keys keys, int seconds);
    }

    /** L'AssumeRole d'un bucket, remplaçable par les tests. BLOQUANT. */
    @FunctionalInterface
    interface Role {
        BucketKeysPort.Keys assume(String sessionName, String sessionPolicy, int seconds);
    }

    /** Nom de bucket S3 accordable (le même motif que {@code RunStorageScope}). */
    private static final java.util.regex.Pattern BUCKET = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    private final URI endpoint;
    private final int seconds;
    private final Sts sts;
    private Role role;

    public YarnS3SessionTokens(String endpoint, long seconds) {
        this(endpoint, seconds, YarnS3SessionTokens::awsSessionToken);
    }

    /**
     * Le mode AssumeRole : {@code roleArn} assumé par l'appelant {@code accessKey}/{@code secretKey} (graal-sts) au STS
     * {@code endpoint}. Vide (rôle ou clés) : le mode GetSessionToken, ou les clés du bucket.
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

    /** La politique de session : lecture-écriture sur le seul {@code bucket} (objets, liste, envois en plusieurs parties). */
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
     * Les clés à remettre au client, mode AssumeRole : bornées au bucket {@code bucket} ; vide sur refus ou panne
     * (jamais les clés durables à la place). {@code keys} sert au seul contrôle d'hôte et à l'endpoint et la région rendus.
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
            log.warn("Pont YARN : bucket servi par un autre hôte que le STS de l'exploitant, aucune clé remise au client");
            return Mono.just(Optional.empty());
        }
        String policy;
        try {
            policy = bucketPolicy(bucket);
        } catch (IllegalArgumentException e) {
            log.warn("Pont YARN : nom de bucket non accordable, aucune clé remise au client");
            return Mono.just(Optional.empty());
        }
        String name = StringUtils.left(StringUtils.defaultString(sessionName).replaceAll("[^A-Za-z0-9=,.@_-]", ""), 64);
        return Blocking.call(() -> {
                    BucketKeysPort.Keys t = this.role.assume(StringUtils.defaultIfBlank(name, "graal-yarn-bridge"), policy, this.seconds);
                    return Optional.of(new BucketKeysPort.Keys(t.accessKey(), t.secretKey(), t.sessionToken(), k.endpoint(), k.region()));
                })
                .onErrorResume(e -> {
                    log.warn("Pont YARN : STS AssumeRole en échec ({}), aucune clé remise au client", e.getClass().getName());
                    return Mono.just(Optional.empty());
                });
    }

    YarnS3SessionTokens(String endpoint, long seconds, Sts sts) {
        this.endpoint = StringUtils.isBlank(endpoint) ? null : URI.create(endpoint.strip());
        if (this.endpoint != null && (this.endpoint.getHost() == null
                || !("https".equalsIgnoreCase(this.endpoint.getScheme()) || "http".equalsIgnoreCase(this.endpoint.getScheme())))) {
            throw new IllegalStateException("graal.yarn.s3-sts-endpoint (GRAAL_YARN_S3_STS_ENDPOINT) : une URL http(s)://hôte[:port]");
        }
        if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
            throw new IllegalStateException("graal.yarn.s3-session-seconds (GRAAL_YARN_S3_SESSION_SECONDS) : de "
                    + MIN_SECONDS + " à " + MAX_SECONDS + " secondes");
        }
        this.seconds = (int) seconds;
        this.sts = sts;
    }

    public boolean enabled() {
        return this.endpoint != null;
    }

    /** Les clés à remettre au client : temporaires si l'échange est armé, celles du bucket sinon ; vide sur refus. */
    public Mono<Optional<BucketKeysPort.Keys>> exchange(Optional<BucketKeysPort.Keys> keys) {
        if (!enabled() || keys.isEmpty()) {
            return Mono.just(keys);
        }
        BucketKeysPort.Keys k = keys.get();
        if (!sameHost(k.endpoint())) {
            log.warn("Pont YARN : bucket servi par un autre hôte que le STS de l'exploitant, aucune clé remise au client");
            return Mono.just(Optional.empty());
        }
        return Blocking.call(() -> Optional.of(this.sts.sessionToken(this.endpoint, k, this.seconds)))
                .onErrorResume(e -> {
                    // Par sa seule classe : un message du SDK peut citer la requête signée.
                    log.warn("Pont YARN : STS GetSessionToken en échec ({}), aucune clé remise au client", e.getClass().getName());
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
