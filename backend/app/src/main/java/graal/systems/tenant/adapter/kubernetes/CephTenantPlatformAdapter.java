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
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.RgwAdminBuilder;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.http.async.SdkAsyncHttpClient;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3AsyncClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;



/**
 * Le stockage objet d'un locataire sur le <strong>RGW Ceph</strong> : un utilisateur RGW par
 * locataire, trois buckets ({@code <id>-libraries}, {@code <id>-projects} et, depuis le 2026-10-30,
 * {@code <id>-datalake} : voir {@link TenantBuckets}), et les identifiants scelles dans les
 * metadonnees (ADR 0015). Les trois buckets partagent l'utilisateur et sa premiere cle S3 : ajouter le
 * lac a un locataire existant ne fait tourner aucune cle.
 *
 * <p>C'est l'adaptateur de <strong>dev et de prod</strong> ({@code api.s3.adminType: ceph}).
 * {@link MinioTenantPlatformAdapter} est celui de la boucle locale.
 *
 * <h2>Ce qui a ete corrige le 2026-09-26, et qui n'avait jamais tourne</h2>
 * <p>Cet adaptateur n'a <strong>jamais ete execute contre un Ceph reel</strong> (dette 27 de
 * {@code backend/CLAUDE.md}), et son seul test etait un {@code @Test} au corps entierement
 * commente. Or c'est le premier appel qui part apres un deploiement : {@code POST /tenants}.
 * Cinq defauts relus un par un, tous de la meme famille que ceux deja trouves cote MinIO :</p>
 * <ol>
 *   <li><strong>{@code "null/admin"}.</strong> L'endpoint venait de
 *       {@code platformDefaultConfig.getMetadatas().get(...)} sans controle : absent, la
 *       concatenation produisait l'URL litterale {@code null/admin} et l'erreur ne nommait
 *       rien. Meme correctif que MinIO : {@link #endpointFor} rend
 *       {@code TENANT_CONFIGURATION_ERROR} en nommant {@code GRAAL_S3_ENDPOINT_INTERNAL}.</li>
 *   <li><strong>La suppression laissait l'utilisateur RGW.</strong> {@code removeBucket} seul :
 *       le locataire supprime, son identite S3 restait valide, avec ses cles. Meme famille que
 *       les trois realms Keycloak orphelins du chantier 11.</li>
 *   <li><strong>Blocage sur la boucle d'evenements.</strong> {@code RgwAdmin} est un client
 *       <strong>bloquant</strong> (OkHttp) ; {@code createTenantResources} etait bien sur
 *       {@code boundedElastic()}, {@code deleteTenantResources} <strong>ne l'etait pas</strong>.
 *       En WebFlux, c'est un thread d'event-loop qu'on immobilise sur un appel reseau.</li>
 *   <li><strong>{@code get(0)} et {@code Optional.get()} nus.</strong> Un utilisateur existant
 *       sans cle S3, ou disparu entre le {@code createUser} et le {@code getUserInfo}, sortait
 *       en {@code IndexOutOfBoundsException} / {@code NoSuchElementException} — donc en 500
 *       anonyme, sur le chemin de creation d'un locataire.</li>
 *   <li><strong>Aucune verification positive.</strong> C'est la lecon la plus chere du chantier
 *       11 : SeaweedFS acceptait les appels d'administration MinIO en les transformant en
 *       OBJETS, et un locataire repartait avec des identifiants inexistants. On ne suppose donc
 *       plus : apres creation, une requete S3 <strong>signee avec les cles du locataire</strong>
 *       ({@code HeadBucket}) doit reussir, sinon la creation echoue en le disant.</li>
 * </ol>
 *
 * <p>Reste non verifie, et c'est dit : <strong>rien de tout ceci n'a tourne contre un vrai
 * RGW</strong>. Les cinq correctifs sont des defauts lus dans le code et couverts par
 * {@code CephTenantPlatformAdapterTests} avec un {@code RgwAdmin} simule. La premiere creation de
 * locataire sur {@code dev} reste la mesure qui compte.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CephTenantPlatformAdapter implements TenantPlatformAdapter {

    private static final List<String> BUCKET_PREFIXES = TenantBuckets.PREFIXES;
    /** Le coffre des locataires (ADR 0015) : les identifiants S3 sont scelles dans les metadonnees, plus dans Vault. */
    private final TenantSecretStore tenantSecretStore;
    private final PlatformDefaultConfig platformDefaultConfig;
    @Value("${s3.admin.access-id}")
    private String adminAccessKey;

    @Value("${s3.admin.access-secret}")
    private String adminSecretKey;

    @Getter
    private SdkAsyncHttpClient httpClient;

    /** Couture de test du vrai contexte (il n'y a pas de RGW dans la suite) ; {@code null} = le vrai client. */
    private volatile java.util.function.Function<String, RgwAdmin> rgwAdmins;

    /** Remplace la fabrique d'administration RGW ; rend la précédente pour qu'un test la remette. */
    public java.util.function.Function<String, RgwAdmin> setRgwAdmins(java.util.function.Function<String, RgwAdmin> rgwAdmins) {
        java.util.function.Function<String, RgwAdmin> previous = this.rgwAdmins;
        this.rgwAdmins = rgwAdmins;
        return previous;
    }

    @PostConstruct
    public void init() {
        // Certificats VÉRIFIÉS (2026-10-05) : le RGW est en HTTP interne, MinIO local aussi ; un S3
        // en HTTPS à certificat privé se déclare par le truststore de la JVM (NoInsecureTlsTest).
        this.httpClient = NettyNioAsyncHttpClient.builder()
                .writeTimeout(Duration.ofMillis(3000))
                .connectionTimeout(Duration.ofMillis(3000))
                .maxConcurrency(64)
                .build();
    }

    @Override
    public boolean isSupported(String type) {
        return "ceph" .equalsIgnoreCase(type);
    }

    /**
     * L'endpoint interne du stockage, par defaut de plateforme ({@code platform.default.metadatas},
     * alimente par {@code GRAAL_S3_ENDPOINT_INTERNAL}).
     *
     * <p>Absent, on le DIT. Avant, {@code null} etait concatene : l'administration RGW etait
     * appelee sur l'URL litterale {@code null/admin}, et l'erreur ne nommait ni la cle ni la
     * variable. Strictement le meme correctif que {@code MinioTenantPlatformAdapter.endpointFor}.
     */
    String endpointFor(String prefix) {
        String key = prefix + "-blob-storage-endpoint-internal";
        String endpoint = this.platformDefaultConfig.getMetadatas().get(key);
        if (endpoint == null || endpoint.isBlank()) {
            log.error("platform.default.metadatas.{} est vide : poser GRAAL_S3_ENDPOINT_INTERNAL (backend/ENV.md SS2.4)", key);
            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
        return endpoint;
    }

    /**
     * La couture de test : {@code RgwAdmin} est une interface, mais sa construction est un
     * builder qui ouvre une connexion. L'isoler ici permet d'eprouver la logique de cet
     * adaptateur sans un vrai RGW — ce qui, vu qu'il n'a jamais tourne contre un vrai RGW, est
     * la seule couverture possible aujourd'hui.
     */
    RgwAdmin rgwAdmin(String endpoint) {
        java.util.function.Function<String, RgwAdmin> seam = this.rgwAdmins;
        if (seam != null) {
            return seam.apply(endpoint);
        }
        return new RgwAdminBuilder()
                .accessKey(this.adminAccessKey)
                .secretKey(this.adminSecretKey)
                .endpoint(endpoint + "/admin")
                .build();
    }

    public S3AsyncClient s3Client(Metadata metadata, String prefix) {
        // 2026-10-03 : un locataire sans stockage configuré rendait 500 (NPE sur .toString()) ; 400 nommé.
        String accessKeyId = graal.systems.core.TenantStorage.require(metadata, prefix + "-blob-storage-access-id");
        String accessKeySecret = graal.systems.core.TenantStorage.require(metadata, prefix + "-blob-storage-access-secret");
        String region = graal.systems.core.TenantStorage.require(metadata, prefix + "-blob-storage-region");
        String endpoint = graal.systems.core.TenantStorage.endpoint(metadata, prefix);
        Boolean pathStyleAccess = Boolean.valueOf(metadata.any().getOrDefault(prefix + "-blob-storage-path-style-access", "false").toString());

        AwsBasicCredentials credentialsProvider = AwsBasicCredentials.create(
                accessKeyId, accessKeySecret);

        S3Configuration serviceConfiguration = S3Configuration.builder()
                .checksumValidationEnabled(false)
                .chunkedEncodingEnabled(true)
                .pathStyleAccessEnabled(pathStyleAccess)
                .build();
        S3AsyncClientBuilder b = S3AsyncClient.builder().httpClient(this.httpClient)
                .region(Region.of(region))
                .credentialsProvider(() -> credentialsProvider)
                .serviceConfiguration(serviceConfiguration);

        if (endpoint != null) {
            b = b.endpointOverride(URI.create(endpoint));
        }
        return b.build();
    }

    @Override
    public Mono<Tenant> deleteTenantResources(Tenant tenant) {
        // `boundedElastic` : RgwAdmin est un client BLOQUANT (OkHttp). Sans ce `subscribeOn`, la
        // suppression d'un locataire immobilise un thread d'event-loop de Netty sur un appel
        // reseau — `createTenantResources` l'avait, celle-ci ne l'avait pas.
        return Mono.fromCallable(() -> {
            BUCKET_PREFIXES.forEach(prefix -> {
                String bucket = tenant.getId() + "-" + prefix;
                RgwAdmin rgwAdmin = rgwAdmin(endpointFor(prefix));
                // Idempotent : un bucket deja absent n'est pas une erreur. `removeBucket` de
                // radosgw-admin4j passe `purge-objects`, donc un bucket NON VIDE part aussi —
                // c'est voulu, la suppression d'un locataire supprime ses donnees.
                try {
                    rgwAdmin.removeBucket(bucket);
                } catch (RuntimeException e) {
                    log.info("Bucket RGW {} deja absent ou non supprimable pour le locataire {} ({})",
                            bucket, tenant.getId(), e.getMessage());
                }
            });
            // L'UTILISATEUR RGW, qui survivait. Un locataire supprime laissait derriere lui une
            // identite S3 valide, avec ses cles : c'est la meme famille que les trois realms
            // Keycloak orphelins du chantier 11. Un seul utilisateur pour les trois buckets, donc
            // une seule suppression, APRES les buckets (RGW refuse de supprimer un proprietaire
            // qui a encore des buckets).
            try {
                rgwAdmin(endpointFor(BUCKET_PREFIXES.get(0))).removeUser(tenant.getId());
            } catch (RuntimeException e) {
                log.info("Utilisateur RGW {} deja absent ({})", tenant.getId(), e.getMessage());
            }
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Tenant> createTenantResources(Tenant tenant) {
        return Mono.fromCallable(() -> {

            if (tenant.getMetadata() == null) {
                tenant.setMetadata(new Metadata());
            }

            BUCKET_PREFIXES.forEach(prefix -> {
                boolean datalake = TenantBuckets.DATALAKE.equals(prefix);
                if (datalake) {
                    if (TenantBuckets.foreignDatalake(tenant)) {
                        return;
                    }
                    // Réglages absents seulement (endpoint, région…) : un lac posé à la main garde les siens.
                    TenantBuckets.completeDatalakeSettings(tenant, this.platformDefaultConfig);
                }

                // Reprovisionnement idempotent (2026-10-04) : des clés en place qu'une requête signée accepte
                // ne déclenchent NI création d'utilisateur NI génération de clé ; un run en cours les détient.
                // Le lac est éprouvé sur SON bucket s'il en a un (posé à la main en dev, 2026-10-30).
                String inPlace = TenantBuckets.inPlace(tenant, prefix);
                if (keysStillWork(tenant, prefix, inPlace)) {
                    log.info("Bucket {} : les identifiants en place sont acceptés, l'utilisateur RGW n'est pas touché", inPlace);
                    tenant.getMetadata().set(prefix + "-blob-storage-bucket", inPlace);
                    return;
                }

                String bucket = TenantBuckets.ours(tenant, prefix);
                log.info("Create bucket {} on Ceph for {}/{}...", bucket, tenant.getName(), tenant.getId());
                if (datalake) {
                    // Clés absentes ou REFUSÉES : le lac est (re)créé sur le stockage de la plateforme, avec ses réglages.
                    TenantBuckets.platformDatalakeSettings(tenant, this.platformDefaultConfig);
                }

                RgwAdmin rgwAdmin = rgwAdmin(endpointFor(prefix));

                try {
                    // Create user
                    Map<String, String> params = Map.of(
                            "format", "json",
                            "key-type", "s3",
                            "generate-key", "true"
                    );

                    log.info("Creating Ceph Object user {} for tenant {}/{}", tenant.getId(), tenant.getId(), tenant.getName());
                    User user;
                    try {
                        user = rgwAdmin.createUser(tenant.getId(), params);
                    } catch (RgwAdminException e) {
                        log.info("Ceph Object user {} for tenant {}/{} already exists", tenant.getId(), tenant.getId(), tenant.getName());
                        // `.get()` NU sur l'Optional : si l'utilisateur a disparu entre le
                        // createUser et cette relecture (ou si le RGW rend autre chose que ce
                        // qu'on croit), c'etait un NoSuchElementException, donc un 500 anonyme au
                        // milieu de la creation d'un locataire. On le nomme.
                        user = rgwAdmin.getUserInfo(tenant.getId()).orElseThrow(() -> {
                            log.error("Le RGW dit que l'utilisateur {} existe deja et ne le rend pas : administration RGW incoherente",
                                    tenant.getId());
                            return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                        });
                    }
                    // `get(0)` NU : un utilisateur RGW existant SANS cle S3 (cree a la main sans
                    // `generate-key`, ou dont les cles ont ete revoquees) sortait en
                    // IndexOutOfBoundsException.
                    if (user.getS3Credentials() == null || user.getS3Credentials().isEmpty()) {
                        log.error("L'utilisateur RGW {} n'a aucune cle S3 : la creer avec"
                                + " `radosgw-admin key create --uid={} --key-type=s3 --gen-access-key`",
                                tenant.getId(), tenant.getId());
                        throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                    }
                    S3Credential credentials = user.getS3Credentials().get(0);

                    String accessKey = credentials.getAccessKey();
                    String secretKey = credentials.getSecretKey();

                    tenant.getMetadata().set(prefix + "-blob-storage-access-id", accessKey);
                    tenant.getMetadata().set(prefix + "-blob-storage-access-secret", secretKey);
                    tenant.getMetadata().set(prefix + "-blob-storage-bucket", bucket);

                    S3AsyncClient s3AsyncClient = s3Client(tenant.getMetadata(), prefix);

                    // Create bucket. `.join()` : le futur n'etait jamais attendu, donc un
                    // echec de creation passait inapercu et le locataire naissait sans bucket.
                    CreateBucketRequest request = CreateBucketRequest.builder()
                            .bucket(bucket)
                            .build();
                    createBucketIfAbsent(s3AsyncClient, request);

                    // ── LA PREUVE, et pourquoi elle n'est pas facultative ──────────────────
                    // Lecon du chantier 11 : SeaweedFS acceptait les appels d'administration
                    // MinIO en les transformant en OBJETS — trois appels, trois objets, aucune
                    // erreur — et le locataire repartait avec des identifiants inexistants,
                    // decouverts en 403 a sa premiere requete signee. On ne suppose donc plus
                    // qu'un 2xx d'administration veut dire que ca marche : on refait UNE requete
                    // S3 signee AVEC LES CLES DU LOCATAIRE. Si elle echoue, la creation echoue
                    // ici, ou on sait encore pourquoi.
                    verifierAcces(tenant, bucket, s3AsyncClient);

                    // ADR 0015 : scelles dans les metadonnees (plus de sentinelle, plus de Vault).
                    // Le nom du bucket n'est pas un secret et reste en clair.
                    this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-id", accessKey);
                    this.tenantSecretStore.sealInto(tenant, prefix + "-blob-storage-access-secret", secretKey);
                    tenant.getMetadata().set(prefix + "-blob-storage-bucket", bucket);

                } catch (InternalException e) {
                    // ⚠️ NE PAS RE-EMBALLER. Le `catch (Exception)` ci-dessous enveloppait TOUT
                    // dans une RuntimeException, y compris les erreurs qu'on vient de nommer :
                    // le code `TENANT_CONFIGURATION_ERROR` etait perdu et le client recevait un
                    // 500 `UNKNOWN`. Nommer une erreur puis l'emballer ne sert a rien.
                    throw e;
                } catch (Exception e) {
                    log.error("Error when creating bucket " + bucket, e);
                    throw new RuntimeException(e);
                }
            });
            return tenant;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Cree le bucket ; s'il existe deja ET appartient au locataire ({@code BucketAlreadyOwnedByYou}),
     * c'est le cas du reprovisionnement (2026-10-03) : rien a faire. S'il appartient a un AUTRE
     * proprietaire ({@code BucketAlreadyExists}), on refuse en le nommant : les donnees du locataire
     * iraient dans le bucket de quelqu'un d'autre.
     */
    void createBucketIfAbsent(S3AsyncClient s3AsyncClient, CreateBucketRequest request) {
        try {
            s3AsyncClient.createBucket(request).join();
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException) {
                log.info("Bucket {} deja present et au locataire : conserve", request.bucket());
                return;
            }
            if (e.getCause() instanceof software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException) {
                log.error("Le bucket {} existe et appartient a un AUTRE proprietaire : le locataire ne peut pas l'utiliser",
                        request.bucket());
                throw StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException(
                        "Bucket " + request.bucket() + " already exists and belongs to another owner");
            }
            throw e;
        }
    }

    /**
     * Une requete S3 <strong>signee avec les cles du locataire</strong> sur son propre bucket.
     *
     * <p>{@code HeadBucket} suffit et ne lit rien : il repond 200 si les identifiants sont
     * acceptes ET si le bucket est visible par eux. C'est exactement ce que l'administration RGW
     * ne prouve pas.
     */
    /**
     * Les clés du préfixe, déjà dans les métadonnées (en clair ou scellées), voient-elles le bucket ?
     * {@code false} si elles manquent ou si l'endpoint les refuse (réponse d'erreur S3) ; toute autre erreur
     * fait échouer l'appel sans rien réécrire (une panne passagère ne doit pas faire tourner les clés).
     */
    boolean keysStillWork(Tenant tenant, String prefix, String bucket) {
        String id = clear(tenant, prefix + "-blob-storage-access-id");
        String secret = clear(tenant, prefix + "-blob-storage-access-secret");
        if (id == null || secret == null) {
            return false;
        }
        Metadata probe = new Metadata();
        tenant.getMetadata().any().forEach(probe::set);
        probe.set(prefix + "-blob-storage-access-id", id);
        probe.set(prefix + "-blob-storage-access-secret", secret);
        try {
            s3Client(probe, prefix).headBucket(HeadBucketRequest.builder().bucket(bucket).build()).join();
            return true;
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof software.amazon.awssdk.services.s3.model.S3Exception refused) {
                log.info("Bucket {} : les identifiants en place sont refusés ({}), ils seront recréés", bucket, refused.statusCode());
                return false;
            }
            log.error("Bucket {} : vérification des identifiants impossible, rien n'est réécrit", bucket, e);
            throw new IllegalStateException("S3 credentials check failed for bucket " + bucket, e);
        } catch (InternalException e) {
            // métadonnée de configuration manquante (région, endpoint) : le chemin de création la nommera
            return false;
        }
    }

    private String clear(Tenant tenant, String key) {
        Object value = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get(key);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return this.tenantSecretStore.isSealed(text) ? this.tenantSecretStore.open(tenant, key, text) : text;
    }

    void verifierAcces(Tenant tenant, String bucket, S3AsyncClient commeLocataire) {
        try {
            commeLocataire.headBucket(HeadBucketRequest.builder().bucket(bucket).build()).join();
        } catch (RuntimeException e) {
            log.error("Le bucket {} a ete cree mais les identifiants du locataire {} ne le voient pas :"
                    + " l'administration RGW a repondu 2xx sans rien faire, ou les droits de"
                    + " l'utilisateur ne couvrent pas son bucket", bucket, tenant.getId(), e);
            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
    }

    @Override
    public Mono<Tenant> enrichMetadata(Tenant tenant) {
        return Mono.just(tenant);
    }
}
