package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Bucket;
import graal.systems.system.Job;
import graal.systems.system.LowCodeCredentials;
import graal.systems.core.Secret;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.S3Uri;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.BucketKeysPort;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;

/**
 * The S3 credentials of a low-code run, taken from the BUCKET SECRET that {@code POST /buckets}
 * created (tenant vault, ADR 0015) — never from the DAG (fix/lowcode-definition).
 *
 * <h2>Who is checked: the JOB IDENTITY, not the launcher of the run</h2>
 * <p>Security review of 2026-09-30, item 1. The first version read the bucket and its secrets
 * with the LAUNCHER's permissions: an author without any permission on bucket B of another project wrote
 * {@code bucket: "B"} in their DAG, an administrator or an agent launched the job, and the keys of B
 * arrived in the pod. Now the bucket named by the DAG is only handed over if:</p>
 * <ol>
 *   <li>it belongs to the <strong>job's project</strong>: its label {@value #PROJECT_LABEL} equals
 *       the project identifier (buckets have no project column, and the contract is frozen:
 *       the label is the existing field that says so; only whoever can modify the bucket sets it);</li>
 *   <li>the <strong>job's identity</strong> holds, through ITS OWN assignments only
 *       ({@code RbacService#hasPermission(tenant, scope, "client", identityId)}, without
 *       the administrator or the internal token), {@code /bucket/read} on that bucket — and
 *       {@code /bucket/edit} if the DAG writes to it.</li>
 * </ol>
 * <p>The launcher, whatever their permissions, does not enter into the decision. Once it is made,
 * the two secrets OF THIS bucket are opened under system authentication: it is the bucket, already
 * authorized, that designates its secrets. Any refusal returns the same 400 {@code LOWCODE_S3_BUCKET}, which
 * does not say which criterion is missing (it does not reveal that a bucket exists outside the project).</p>
 *
 * <p><strong>A single bucket per DAG</strong> (fixed variable names). The endpoint comes from the bucket,
 * never from the DAG (item 2), and must not carry credentials in its URL (item 5a): it is written
 * in clear in the pod spec ({@code AWS_ENDPOINT_URL}).</p>
 */
@Slf4j
@Component
public class LowCodeS3Credentials implements BucketKeysPort {

    /** Keys of the run's Secret (distinct from the libraries' {@code AWS_*}, read by {@code prepare-s3}). */
    static final String SECRET_ACCESS_KEY = "LOWCODE_S3_ACCESS_KEY_ID";
    static final String SECRET_SECRET_KEY = "LOWCODE_S3_SECRET_ACCESS_KEY";
    /** The label of a bucket that attaches it to a project. */
    public static final String PROJECT_LABEL = LowCodeCredentials.PROJECT_LABEL;

    private final BucketManagerInputPort bucketManagerInputPort;
    private final SecretManagerInputPort secretManagerInputPort;
    private final RbacService rbacService;
    private final String issuers;

    public LowCodeS3Credentials(BucketManagerInputPort bucketManagerInputPort, SecretManagerInputPort secretManagerInputPort,
                                RbacService rbacService, @Value("${keycloak.issuers:}") String issuers) {
        this.bucketManagerInputPort = bucketManagerInputPort;
        this.secretManagerInputPort = secretManagerInputPort;
        this.rbacService = rbacService;
        this.issuers = issuers;
    }

    /**
     * @param accessKey the clear value of the access key id (run Secret only)
     * @param secretKey the clear value of the secret (run Secret only)
     * @param endpoint  the bucket's endpoint, not a secret ({@code AWS_ENDPOINT_URL}), may be empty
     * @param region    the bucket's region, may be null (S3A of a Hadoop run: {@link HadoopS3Access})
     * @param pathStyleAccess the bucket's path style, may be null (default: yes)
     */
    public record Resolved(String accessKey, String secretKey, String endpoint, String region, Boolean pathStyleAccess) {

        public Resolved(String accessKey, String secretKey, String endpoint) {
            this(accessKey, secretKey, endpoint, null, null);
        }

        @Override
        public String toString() {
            return "Resolved[endpoint=" + this.endpoint + "]";
        }
    }

    /** Empty if the job is not low-code or if its DAG has no S3 connector. */
    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof LowCodeOptions options)) {
            return Mono.just(Optional.empty());
        }
        JsonNode definition = options.getDefinition();
        Set<String> buckets = LowCodeCredentials.s3Buckets(definition);
        if (buckets.isEmpty()) {
            return Mono.just(Optional.empty());
        }
        if (buckets.size() > 1) {
            return Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                    "A low-code DAG reads and writes a single S3 bucket in this version, this one names " + buckets));
        }
        return resolveNamed(tenant, job, buckets.iterator().next(), LowCodeCredentials.writesS3(definition));
    }

    /**
     * The bucket {@code name} for the job's identity, under the same rules (project label, {@code /bucket/read}
     * and {@code /bucket/edit} if {@code writes}): also used by the runs of YARN applications, whose job names
     * the bucket of its bridge (label {@code graal.systems/yarn-bucket}, ADR 0054).
     */
    public Mono<Optional<Resolved>> resolveNamed(Tenant tenant, Job job, String name, boolean writes) {
        return resolveFor(tenant, job.getIdentityId(), job.getProjectId(), "job " + job.getId(), name, writes);
    }

    /**
     * The YARN bridge (ADR 0054): the keys of the bridge's bucket for the Hadoop client, under the rules of a run
     * of this bridge (identity and project of the bridge, read AND write — the client writes its staging). Empty
     * on any refusal.
     */
    @Override
    public Mono<Optional<BucketKeysPort.Keys>> keysFor(Tenant tenant, String identityId, String projectId, String bucketName) {
        return resolveFor(tenant, identityId, projectId, "bridge", bucketName, true)
                .map(r -> r.map(k -> new BucketKeysPort.Keys(k.accessKey(), k.secretKey(), null, k.endpoint(), k.region())))
                // A refusal (missing criterion) returns "no keys"; any other error too — reading the bridge does not
                // fail because of them — but logged by its class only: a decoding message can quote a
                // byte of the data, and the bucket name comes from editable metadata (review of 2026-10-23, item 5).
                .onErrorResume(e -> {
                    if (e instanceof graal.systems.core.InternalException ie && ie.getError() != null
                            && StandardErrorCodes.LOWCODE_S3_BUCKET.getCode().equals(ie.getError().getCode())) {
                        log.debug("YARN bridge: S3 keys refused (bucket or identity criterion missing)");
                    } else {
                        log.warn("YARN bridge: S3 keys not read ({})", e.getClass().getName());
                    }
                    return Mono.just(Optional.empty());
                });
    }

    private Mono<Optional<Resolved>> resolveFor(Tenant tenant, String identityId, String projectId, String subject,
                                                String name, boolean writes) {
        Mono<Resolved> refused = Mono.error(() -> StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                "No bucket s3://" + name + " is usable by the identity of " + subject
                        + ": it must carry the label " + PROJECT_LABEL + "=" + projectId
                        + " and grant this identity /bucket/read" + (writes ? " and /bucket/edit" : "")));
        if (StringUtils.isBlank(identityId) || StringUtils.isBlank(projectId)) {
            return refused.map(Optional::of);
        }
        // The LIST is read under system authentication (the launcher does not enter into it); the DECISION
        // is made on the assignments of the job identity only.
        // Control review of 2026-09-30, item 2: RBAC applies BEFORE selection (a
        // `.next()` took the first candidate, permissions or not), and more than one candidate is a refusal:
        // we do not choose between two buckets with the same name.
        return SystemAuthentications.runAsSystem(this.bucketManagerInputPort.findBuckets(tenant)
                        .filter(b -> name.equals(s3BucketName(b)))
                        .filter(b -> b.getLabels() != null && StringUtils.equals(b.getLabels().get(PROJECT_LABEL), projectId))
                        .collectList(), tenant.getId(), this.issuers)
                .flatMapMany(Flux::fromIterable)
                .filterWhen(b -> granted(tenant, b, identityId, CommonActions.BUCKET_READ))
                .filterWhen(b -> writes ? granted(tenant, b, identityId, CommonActions.BUCKET_EDIT) : Mono.just(true))
                .collectList()
                .flatMap(candidates -> candidates.size() == 1
                        ? Mono.just(candidates.get(0))
                        : candidates.isEmpty() ? Mono.<Bucket>empty()
                        : Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                                candidates.size() + " buckets s3://" + name + " are usable by the identity of " + subject
                                        + " in project " + projectId + ": refused, a run gets the keys of a single bucket")))
                .flatMap(b -> SystemAuthentications.runAsSystem(credentials(tenant, b), tenant.getId(), this.issuers))
                .switchIfEmpty(refused)
                .map(Optional::of);
    }

    /**
     * The bucket of an {@code s3} connection BOUND to a job (ADR 0109, {@link ConnectionBindings}), designated by
     * its ID: the same rules as for a DAG — project label, {@code /bucket/read} (and {@code /bucket/edit}
     * for a destination) carried by the job's IDENTITY, never by whoever launches it. Refusal: the one the caller
     * names.
     * Returns the bucket (its S3 name fills the {@code _BUCKET} variable) and its keys.
     */
    Mono<java.util.Map.Entry<Bucket, Resolved>> resolveById(Tenant tenant, Job job, String bucketId, boolean writes,
                                                           java.util.function.Supplier<RuntimeException> refusal) {
        if (StringUtils.isBlank(job.getIdentityId()) || StringUtils.isBlank(job.getProjectId()) || StringUtils.isBlank(bucketId)) {
            return Mono.error(refusal);
        }
        return SystemAuthentications.runAsSystem(this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId), tenant.getId(), this.issuers)
                // Missing (explicit 404): the same refusal as an unmet criterion — it does not say that a bucket exists.
                .onErrorResume(graal.systems.core.InternalException.class, e -> Mono.empty())
                .filter(b -> b.getLabels() != null && StringUtils.equals(b.getLabels().get(PROJECT_LABEL), job.getProjectId()))
                .filterWhen(b -> granted(tenant, b, job.getIdentityId(), CommonActions.BUCKET_READ))
                .filterWhen(b -> writes ? granted(tenant, b, job.getIdentityId(), CommonActions.BUCKET_EDIT) : Mono.just(true))
                .flatMap(b -> SystemAuthentications.runAsSystem(credentials(tenant, b), tenant.getId(), this.issuers)
                        .map(keys -> java.util.Map.entry(b, keys)))
                .switchIfEmpty(Mono.error(refusal));
    }

    private Mono<Boolean> granted(Tenant tenant, Bucket bucket, String identityId, String permission) {
        return this.rbacService.hasPermission(tenant, Scope.of(CommonActions.BUCKET, bucket.getId(), permission), "client", identityId)
                .defaultIfEmpty(false);
    }

    private Mono<Resolved> credentials(Tenant tenant, Bucket bucket) {
        String accessId;
        String secretId;
        String endpoint;
        String region;
        Boolean pathStyle;
        if (bucket.getUri() instanceof ManagedS3Uri managed) {
            accessId = managed.getAccessKey();
            secretId = managed.getSecretKey();
            endpoint = managed.getEndpoint();
            region = managed.getRegion();
            pathStyle = managed.getPathStyleAccess();
        } else if (bucket.getUri() instanceof S3Uri s3) {
            accessId = s3.getAccessKey();
            secretId = s3.getSecretKey();
            endpoint = s3.getEndpoint();
            region = s3.getRegion();
            pathStyle = null;
        } else {
            return Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException("Bucket " + bucket.getId() + " is not a S3 bucket"));
        }
        if (accessId == null || secretId == null) {
            return Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException("Bucket " + bucket.getId() + " has no credentials"));
        }
        if (hasUserInfo(endpoint)) {
            return Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                    "The endpoint of bucket " + bucket.getId() + " carries credentials in its URL: it would be written in the pod spec"));
        }
        String bucketEndpoint = endpoint == null ? "" : endpoint;
        return Mono.zip(
                        this.secretManagerInputPort.findSecretById(tenant, accessId),
                        this.secretManagerInputPort.findSecretById(tenant, secretId))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                        "The credentials of bucket " + bucket.getId() + " are not readable")))
                // Control review of 2026-09-30, point 1 (BLOCKING): `uri.access_key`/`secret_key`
                // are secret IDS, which a PATCH could point at the secrets
                // of another bucket. A secret is opened only if it carries the label `bucket` = THIS bucket,
                // set at its creation (BucketManager.createBucket) and which nothing allows changing.
                .flatMap(t2 -> belongsTo(t2.getT1(), bucket) && belongsTo(t2.getT2(), bucket)
                        ? Mono.just(new Resolved(decode(t2.getT1().getData()), decode(t2.getT2().getData()), bucketEndpoint,
                                region, pathStyle))
                        : Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                                "The credentials referenced by bucket " + bucket.getId() + " do not belong to it")));
    }

    /** True if the URL carries a {@code user[:password]@} (or is not a readable URL). */
    static boolean belongsTo(Secret secret, Bucket bucket) {
        return secret != null && secret.getLabels() != null
                && StringUtils.equals(secret.getLabels().get(LowCodeCredentials.SECRET_BUCKET_LABEL), bucket.getId());
    }

    static boolean hasUserInfo(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(endpoint.contains("://") ? endpoint : "https://" + endpoint);
            return uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"));
        } catch (IllegalArgumentException e) {
            return endpoint.contains("@");
        }
    }

    /** The S3 name of a graal bucket: the host of {@code s3://<name>/…}, or {@code null}. */
    static String s3BucketName(Bucket bucket) {
        if (!(bucket.getUri() instanceof S3Uri) && !(bucket.getUri() instanceof ManagedS3Uri)) {
            return null;
        }
        String path = bucket.getUri().getPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            return URI.create(path).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }
}
