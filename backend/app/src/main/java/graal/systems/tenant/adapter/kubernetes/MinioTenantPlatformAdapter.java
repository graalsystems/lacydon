package graal.systems.tenant.adapter.kubernetes;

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

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.reactive.Blocking;
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveBucketArgs;
import io.minio.admin.MinioAdminClient;
import io.minio.admin.UserInfo;
import io.minio.errors.ErrorResponseException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * Ressources S3 d'un locataire sur un endpoint compatible MinIO : trois buckets
 * ({@code <id>-libraries}, {@code <id>-projects} et, depuis le 2026-10-30, {@code <id>-datalake} :
 * voir {@link TenantBuckets}), et pour chacun un utilisateur et une
 * politique qui le bornent a ce bucket. Les identifiants vont dans les metadonnees du
 * locataire, scelles par le {@link TenantSecretStore} (ADR 0015) — plus dans Vault.
 *
 * <h2>Et quand l'endpoint n'est pas MinIO</h2>
 * <p>La boucle locale sert du S3 par SeaweedFS ({@code dev/compose.yaml}), qui parle S3 mais
 * n'implemente pas l'API d'administration MinIO ({@code /minio/admin/v3/…}). Et il ne la
 * REFUSE pas : mesure le 2026-09-25 sur le premier locataire cree, SeaweedFS a pris
 * {@code PUT /minio/admin/v3/add-canned-policy} pour un {@code PutObject} dans un bucket
 * {@code minio} qu'il a cree a la volee — trois « appels » devenus trois objets, aucune erreur,
 * et le locataire est reparti avec un utilisateur qui n'existait nulle part ({@code 403} a la
 * premiere requete signee). Un echec qui ressemble a un succes : exactement ce qu'il faut sonder.</p>
 *
 * <p>D'ou deux controles POSITIFS, pas un rattrapage d'exception :</p>
 * <ol>
 *   <li><strong>avant</strong> de creer quoi que ce soit, {@code listUsers()} — un GET, qui ne
 *       cree rien : {@code 404} sur SeaweedFS ({@code Request failed with response: …}), une
 *       liste sur MinIO ;</li>
 *   <li><strong>apres</strong> avoir cree l'utilisateur, une requete S3 signee avec SES
 *       identifiants ({@code bucketExists}) : s'ils ne sont pas acceptes, ils ne valent rien.</li>
 * </ol>
 * <p>Dans ces deux cas, et dans ces deux cas seulement, le locataire recoit <strong>les
 * identifiants d'administration de la plateforme</strong>, et on le dit en WARN : l'isolation par
 * locataire n'est pas appliquee. Acceptable sur un poste, jamais sur une plateforme cible — qui est
 * sur Ceph ({@code CephTenantPlatformAdapter}) et n'emprunte pas ce chemin. Une erreur reseau,
 * elle, reste une erreur : on ne degrade pas l'isolation sur un timeout.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MinioTenantPlatformAdapter implements TenantPlatformAdapter {

    static final List<String> BUCKET_PREFIXES = TenantBuckets.PREFIXES;

    /** Ce que minio-admin met devant toute reponse non-2xx (verifie dans le jar 8.5.9). */
    static final String ADMIN_API_FAILURE_PREFIX = "Request failed with response";

    private final TenantSecretStore tenantSecretStore;
    private final PlatformDefaultConfig platformDefaultConfig;
    private final SecureRandom random = new SecureRandom();

    @Value("${s3.admin.access-id}")
    private String adminAccessKey;

    @Value("${s3.admin.access-secret}")
    private String adminSecretKey;

    @Override
    public boolean isSupported(String type) {
        return "minio".equalsIgnoreCase(type);
    }

    /** Identifiants d'un locataire sur un bucket, et si l'isolation par locataire est effective. */
    record Credentials(String accessKey, String secretKey, boolean isolated) {
    }

    @Override
    public Mono<Tenant> deleteTenantResources(Tenant tenant) {
        return Blocking.call(() -> {
            for (String prefix : BUCKET_PREFIXES) {
                String bucket = tenant.getId() + "-" + prefix;
                String endpoint = endpointFor(prefix);
                MinioClient minioClient = minioClient(endpoint);
                try {
                    minioClient.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
                } catch (ErrorResponseException e) {
                    if (!"NoSuchBucket".equals(e.errorResponse().code())) {
                        throw e;
                    }
                    log.info("Bucket {} already absent for tenant {}", bucket, tenant.getId());
                }
                // Utilisateur et politique par bucket : au mieux. Absents sur un endpoint sans API
                // d'administration (SeaweedFS), ou si la creation etait deja retombee sur les
                // identifiants d'administration.
                MinioAdminClient admin = adminClient(endpoint);
                try {
                    admin.deleteUser(bucket);
                } catch (Exception e) {
                    log.debug("No per-tenant user {} to remove ({})", bucket, e.getMessage());
                }
                try {
                    admin.removeCannedPolicy(bucket + "-policy");
                } catch (Exception e) {
                    log.debug("No per-tenant policy {}-policy to remove ({})", bucket, e.getMessage());
                }
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Tenant> createTenantResources(Tenant tenant) {
        return Mono.fromCallable(() -> {
            log.info("Create buckets on Minio for {}/{}...", tenant.getName(), tenant.getId());
            if (tenant.getMetadata() == null) {
                tenant.setMetadata(new Metadata());
            }
            for (String prefix : BUCKET_PREFIXES) {
                boolean datalake = TenantBuckets.DATALAKE.equals(prefix);
                if (datalake) {
                    if (TenantBuckets.foreignDatalake(tenant)) {
                        continue;
                    }
                    // Réglages absents seulement : un lac posé à la main garde son endpoint, sa région…
                    TenantBuckets.completeDatalakeSettings(tenant, this.platformDefaultConfig);
                }
                String endpoint = endpointFor(prefix);
                // Reprovisionnement (2026-10-03) : des cles deja en place et ACCEPTEES par l'endpoint sont
                // gardees telles quelles. Les reecrire changerait le secret sous les runs en cours, qui
                // ont recu l'ancien. Seules des cles absentes ou refusees sont recreees.
                // Les valeurs peuvent arriver SCELLÉES (un objet déjà provisionné, pas relu par le registre) :
                // tester le texte chiffré les déclarait refusées et réécrivait l'utilisateur à chaque appel.
                // Le lac est éprouvé sur SON bucket et SON endpoint (posés à la main en dev, 2026-10-30).
                String bucket = TenantBuckets.ours(tenant, prefix);
                String inPlace = TenantBuckets.inPlace(tenant, prefix);
                String probed = datalake ? tenantEndpoint(tenant, prefix, endpoint) : endpoint;
                boolean ours = inPlace.equals(bucket) && probed.equals(endpoint);
                if (ours) {
                    // Notre bucket d'abord, comme avant : des clés valides sur un bucket disparu sont gardées.
                    ensureBucket(endpoint, bucket);
                }
                String knownId = clear(tenant, prefix + "-blob-storage-access-id");
                String knownSecret = clear(tenant, prefix + "-blob-storage-access-secret");
                if (knownId != null && knownSecret != null) {
                    if (credentialsWork(probed, inPlace, knownId, knownSecret)) {
                        log.info("Bucket {} : les identifiants en place sont acceptes, conserves", inPlace);
                        tenant.getMetadata().set(prefix + "-blob-storage-bucket", inPlace);
                        continue;
                    }
                }
                if (datalake) {
                    // Clés absentes ou REFUSÉES : le lac est (re)créé sur le stockage de la plateforme, avec ses réglages.
                    TenantBuckets.platformDatalakeSettings(tenant, this.platformDefaultConfig);
                }
                if (!ours) {
                    ensureBucket(endpoint, bucket);
                }
                Credentials credentials = perTenantCredentials(tenant, endpoint, bucket);
                this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-id", credentials.accessKey());
                this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-secret", credentials.secretKey());
                // Le nom du bucket n'est pas un secret : il se derive de l'identifiant du locataire.
                // Le legacy le rangeait dans Vault avec les identifiants ; il reste lisible ici.
                tenant.getMetadata().set(prefix + "-blob-storage-bucket", bucket);
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void ensureBucket(String endpoint, String bucket) {
        MinioClient minioClient = minioClient(endpoint);
        try {
            if (!minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
        } catch (Exception e) {
            log.error("Error when creating bucket {} on {}", bucket, endpoint, e);
            throw new RuntimeException(e);
        }
    }

    /** L'endpoint du stockage {@code prefix} lu sur le locataire (interne, sinon public), sinon celui de la plateforme. */
    private static String tenantEndpoint(Tenant tenant, String prefix, String platform) {
        String own = graal.systems.core.TenantStorage.endpoint(tenant.getMetadata(), prefix);
        return own != null ? own : platform;
    }

    /** La valeur en clair d'une métadonnée, qu'elle soit scellée ou non ; {@code null} si absente. */
    private String clear(Tenant tenant, String key) {
        Object value = tenant.getMetadata().any().get(key);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return this.tenantSecretStore.isSealed(text) ? this.tenantSecretStore.open(tenant, key, text) : text;
    }

    /**
     * Une requête signée avec ces clés voit-elle le bucket ? {@code false} seulement sur un REFUS de
     * l'endpoint (réponse d'erreur S3, ou bucket invisible) : c'est alors seulement qu'on recrée l'utilisateur.
     * Toute autre erreur (réseau, délai) fait échouer le reprovisionnement SANS rien réécrire : changer le
     * secret sur une panne passagère couperait les runs qui détiennent l'actuel (2026-10-04).
     */
    boolean credentialsWork(String endpoint, String bucket, String accessKey, String secretKey) {
        try {
            return tenantClient(endpoint, accessKey, secretKey).bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        } catch (ErrorResponseException e) {
            log.info("Bucket {} : les identifiants en place sont refusés ({}), ils seront recréés",
                    bucket, e.errorResponse().code());
            return false;
        } catch (Exception e) {
            log.error("Bucket {} : vérification des identifiants impossible ({}), rien n'est réécrit", bucket, e.getClass().getSimpleName());
            throw new IllegalStateException("S3 credentials check failed for bucket " + bucket, e);
        }
    }

    /** Un client S3 signé avec les clés du locataire (remplaçable en test). */
    MinioClient tenantClient(String endpoint, String accessKey, String secretKey) {
        return MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
    }

    /**
     * Un utilisateur et une politique bornes au bucket. Si l'endpoint n'a pas d'API
     * d'administration MinIO, les identifiants d'administration — en le disant.
     */
    Credentials perTenantCredentials(Tenant tenant, String endpoint, String bucket) {
        String policy = bucket + "-policy";
        String accessKey = bucket;
        String secretKey = randomSecret();
        MinioAdminClient admin = adminClient(endpoint);
        // 1. La sonde : un GET qui ne cree rien. SeaweedFS repond 404 (objet inexistant), MinIO
        //    rend la liste des utilisateurs.
        try {
            admin.listUsers();
        } catch (RuntimeException e) {
            if (!looksLikeMissingAdminApi(e)) {
                throw e;
            }
            return adminCredentials(tenant, endpoint, bucket, "n'expose pas l'API d'administration MinIO ("
                    + e.getMessage().lines().findFirst().orElse("") + ")");
        } catch (Exception e) {
            log.error("Error when probing the MinIO admin API on {}", endpoint, e);
            throw new RuntimeException(e);
        }
        try {
            admin.addCannedPolicy(policy, bucketPolicy(bucket));
            admin.addUser(accessKey, UserInfo.Status.ENABLED, secretKey, policy, null);
            admin.setPolicy(accessKey, false, policy);
        } catch (Exception e) {
            log.error("Error when creating S3 user {} on {}", accessKey, endpoint, e);
            throw new RuntimeException(e);
        }
        // 2. La preuve : les identifiants crees sont-ils acceptes par l'endpoint ?
        try {
            MinioClient asTenant = tenantClient(endpoint, accessKey, secretKey);
            if (asTenant.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                return new Credentials(accessKey, secretKey, true);
            }
            return adminCredentials(tenant, endpoint, bucket, "a cree l'utilisateur " + accessKey + " mais celui-ci ne voit pas son bucket");
        } catch (ErrorResponseException e) {
            return adminCredentials(tenant, endpoint, bucket, "a cree l'utilisateur " + accessKey
                    + " mais refuse ses identifiants (" + e.errorResponse().code() + ")");
        } catch (Exception e) {
            log.error("Error when verifying S3 user {} on {}", accessKey, endpoint, e);
            throw new RuntimeException(e);
        }
    }

    private Credentials adminCredentials(Tenant tenant, String endpoint, String bucket, String why) {
        log.warn("L'endpoint S3 {} {} : le locataire {} recoit les identifiants d'administration de la"
                        + " plateforme pour le bucket {}. L'isolation par locataire n'est PAS appliquee —"
                        + " acceptable sur la boucle locale (SeaweedFS), jamais sur une plateforme cible"
                        + " (Ceph, CephTenantPlatformAdapter).",
                endpoint, why, tenant.getId(), bucket);
        return new Credentials(this.adminAccessKey, this.adminSecretKey, false);
    }

    static boolean looksLikeMissingAdminApi(RuntimeException e) {
        return e.getMessage() != null && e.getMessage().startsWith(ADMIN_API_FAILURE_PREFIX);
    }

    /**
     * L'endpoint interne du stockage, par defaut de plateforme ({@code platform.default.metadatas},
     * alimente par {@code GRAAL_S3_ENDPOINT_INTERNAL}). Absent, on le DIT : avant, le client MinIO
     * levait une {@code IllegalArgumentException} anonyme au milieu de la creation.
     */
    String endpointFor(String prefix) {
        String key = prefix + "-blob-storage-endpoint-internal";
        String endpoint = this.platformDefaultConfig.getMetadatas().get(key);
        if (endpoint == null || endpoint.isBlank()) {
            log.error("platform.default.metadatas.{} est vide : poser GRAAL_S3_ENDPOINT_INTERNAL (backend/ENV.md §2.4)", key);
            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
        return endpoint;
    }

    MinioClient minioClient(String endpoint) {
        return MinioClient.builder().endpoint(endpoint).credentials(this.adminAccessKey, this.adminSecretKey).build();
    }

    MinioAdminClient adminClient(String endpoint) {
        return MinioAdminClient.builder().endpoint(endpoint).credentials(this.adminAccessKey, this.adminSecretKey).build();
    }

    /** 45 octets aleatoires en base64url sans bourrage : 60 caracteres, comme le legacy en tirait. */
    private String randomSecret() {
        byte[] bytes = new byte[45];
        this.random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String bucketPolicy(String bucket) {
        return """
                {
                    "Version": "2012-10-17",
                    "Statement": [
                        {
                            "Effect": "Allow",
                            "Action": [  "s3:ListBucket", "s3:GetBucketLocation", "s3:ListBucketMultipartUploads" ],
                            "Resource": ["arn:aws:s3:::__REPLACE__"]
                        },
                        {
                            "Effect": "Allow",
                            "Action": [
                              "s3:AbortMultipartUpload", "s3:DeleteObject", "s3:GetObject", "s3:PutObject"
                            ],
                            "Resource": ["arn:aws:s3:::__REPLACE__/*"]
                        }
                    ]
                }
                """.replace("__REPLACE__", bucket);
    }

    @Override
    public Mono<Tenant> enrichMetadata(Tenant tenant) {
        return Mono.just(tenant);
    }
}
