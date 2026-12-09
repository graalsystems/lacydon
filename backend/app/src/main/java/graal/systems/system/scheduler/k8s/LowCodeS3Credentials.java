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
 * Les identifiants S3 d'un run low-code, pris dans le SECRET DU BUCKET que {@code POST /buckets} a
 * créé (coffre du locataire, ADR 0015) — jamais dans le DAG (fix/lowcode-definition).
 *
 * <h2>Qui est vérifié : l'IDENTITÉ DU JOB, pas le lanceur du run</h2>
 * <p>Revue de sécurité du 2026-09-30, point 1. La première version lisait le bucket et ses secrets
 * avec les droits du LANCEUR : un auteur sans aucun droit sur le bucket B d'un autre projet écrivait
 * {@code bucket: "B"} dans son DAG, un administrateur ou un agent lançait le job, et les clés de B
 * arrivaient dans le pod. Désormais le bucket nommé par le DAG n'est remis que si :</p>
 * <ol>
 *   <li>il appartient au <strong>projet du job</strong> : son label {@value #PROJECT_LABEL} vaut
 *       l'identifiant du projet (les buckets n'ont pas de colonne projet, et le contrat est gelé :
 *       le label est le champ existant qui le dit ; seul qui peut modifier le bucket le pose) ;</li>
 *   <li>l'<strong>identité du job</strong> porte, par SES SEULES affectations
 *       ({@code RbacService#hasPermission(tenant, scope, "client", identityId)}, sans
 *       l'administrateur ni le jeton interne), {@code /bucket/read} sur ce bucket — et
 *       {@code /bucket/edit} si le DAG y écrit.</li>
 * </ol>
 * <p>Le lanceur, quels que soient ses droits, n'entre pas dans la décision. Une fois celle-ci prise,
 * les deux secrets DE CE bucket sont ouverts sous l'authentification système : c'est le bucket, déjà
 * autorisé, qui désigne ses secrets. Tout refus rend le même 400 {@code LOWCODE_S3_BUCKET}, qui ne
 * dit pas lequel des critères manque (il ne révèle pas qu'un bucket existe hors du projet).</p>
 *
 * <p><strong>Un seul bucket par DAG</strong> (noms de variables fixes). L'endpoint vient du bucket,
 * jamais du DAG (point 2), et ne doit pas porter d'identifiants dans son URL (point 5a) : il est écrit
 * en clair dans la spec du pod ({@code AWS_ENDPOINT_URL}).</p>
 */
@Slf4j
@Component
public class LowCodeS3Credentials implements BucketKeysPort {

    /** Clés du Secret du run (distinctes de {@code AWS_*} des bibliothèques, lues par {@code prepare-s3}). */
    static final String SECRET_ACCESS_KEY = "LOWCODE_S3_ACCESS_KEY_ID";
    static final String SECRET_SECRET_KEY = "LOWCODE_S3_SECRET_ACCESS_KEY";
    /** Le label d'un bucket qui le rattache à un projet. */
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
     * @param accessKey le clair de l'identifiant (Secret du run seulement)
     * @param secretKey le clair du secret (Secret du run seulement)
     * @param endpoint  l'endpoint du bucket, pas un secret ({@code AWS_ENDPOINT_URL}), peut être vide
     * @param region    la région du bucket, peut être nulle (S3A d'un run Hadoop : {@link HadoopS3Access})
     * @param pathStyleAccess le style de chemin du bucket, peut être nul (défaut : oui)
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

    /** Vide si le job n'est pas low-code ou si son DAG n'a pas de connecteur S3. */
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
     * Le bucket {@code name} pour l'identité du job, aux mêmes règles (label du projet, {@code /bucket/read}
     * et {@code /bucket/edit} si {@code writes}) : sert aussi aux runs d'applications YARN, dont le job nomme
     * le bucket de son pont (label {@code graal.systems/yarn-bucket}, ADR 0054).
     */
    public Mono<Optional<Resolved>> resolveNamed(Tenant tenant, Job job, String name, boolean writes) {
        return resolveFor(tenant, job.getIdentityId(), job.getProjectId(), "job " + job.getId(), name, writes);
    }

    /**
     * Le pont YARN (ADR 0054) : les clés du bucket du pont pour le client Hadoop, aux règles d'un run de ce pont
     * (identité et projet du pont, lecture ET écriture — le client écrit son staging). Vide sur tout refus.
     */
    @Override
    public Mono<Optional<BucketKeysPort.Keys>> keysFor(Tenant tenant, String identityId, String projectId, String bucketName) {
        return resolveFor(tenant, identityId, projectId, "bridge", bucketName, true)
                .map(r -> r.map(k -> new BucketKeysPort.Keys(k.accessKey(), k.secretKey(), null, k.endpoint(), k.region())))
                // Un refus (critère manquant) rend « pas de clés » ; toute autre erreur aussi — la lecture du pont ne
                // tombe pas pour elles — mais journalisée par sa seule classe : un message de décodage peut citer un
                // octet de la donnée, et le nom du bucket vient de métadonnées éditables (revue du 2026-10-23, point 5).
                .onErrorResume(e -> {
                    if (e instanceof graal.systems.core.InternalException ie && ie.getError() != null
                            && StandardErrorCodes.LOWCODE_S3_BUCKET.getCode().equals(ie.getError().getCode())) {
                        log.debug("Pont YARN : clés S3 refusées (critère du bucket ou de l'identité manquant)");
                    } else {
                        log.warn("Pont YARN : clés S3 non lues ({})", e.getClass().getName());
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
        // La LISTE est lue sous l'authentification système (le lanceur n'y entre pas) ; la DÉCISION
        // est prise sur les seules affectations de l'identité du job.
        // Revue de contrôle du 2026-09-30, point 2 : le RBAC s'applique AVANT la sélection (un
        // `.next()` prenait le premier candidat, droits ou pas), et plus d'un candidat est un refus :
        // on ne choisit pas entre deux buckets au même nom.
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
     * Le bucket d'une connexion {@code s3} LIÉE à un job (ADR 0109, {@link ConnectionBindings}), désigné par son
     * IDENTIFIANT : les mêmes règles que pour un DAG — label du projet, {@code /bucket/read} (et {@code /bucket/edit}
     * pour une destination) portés par l'IDENTITÉ du job, jamais par le lanceur. Refus : celui que l'appelant nomme.
     * Rend le bucket (son nom S3 sert à la variable {@code _BUCKET}) et ses clés.
     */
    Mono<java.util.Map.Entry<Bucket, Resolved>> resolveById(Tenant tenant, Job job, String bucketId, boolean writes,
                                                           java.util.function.Supplier<RuntimeException> refusal) {
        if (StringUtils.isBlank(job.getIdentityId()) || StringUtils.isBlank(job.getProjectId()) || StringUtils.isBlank(bucketId)) {
            return Mono.error(refusal);
        }
        return SystemAuthentications.runAsSystem(this.bucketManagerInputPort.findBucketByBucketId(tenant, bucketId), tenant.getId(), this.issuers)
                // Absent (404 nommé) : le même refus qu'un critère manquant — il ne dit pas qu'un bucket existe.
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
                // Revue de contrôle du 2026-09-30, point 1 (BLOQUANT) : `uri.access_key`/`secret_key`
                // sont des IDENTIFIANTS de secrets, qu'un PATCH pouvait faire pointer vers les secrets
                // d'un autre bucket. Un secret n'est ouvert que s'il porte le label `bucket` = CE bucket,
                // posé à sa création (BucketManager.createBucket) et que rien ne permet de changer.
                .flatMap(t2 -> belongsTo(t2.getT1(), bucket) && belongsTo(t2.getT2(), bucket)
                        ? Mono.just(new Resolved(decode(t2.getT1().getData()), decode(t2.getT2().getData()), bucketEndpoint,
                                region, pathStyle))
                        : Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                                "The credentials referenced by bucket " + bucket.getId() + " do not belong to it")));
    }

    /** Vrai si l'URL porte un {@code user[:mot de passe]@} (ou n'est pas une URL lisible). */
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

    /** Le nom S3 d'un bucket graal : l'hôte de {@code s3://<nom>/…}, ou {@code null}. */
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
