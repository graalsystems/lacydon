package graal.systems.system.domain;

import java.util.Map;

import graal.systems.system.ManagedS3Uri;

import graal.systems.system.S3Uri;

import graal.systems.system.Uri;

import graal.systems.system.LowCodeCredentials;

import java.util.Objects;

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

import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.SystemAuthentications;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class BucketManager implements BucketManagerInputPort {

    private final InstantFactory instantFactory;
    private final BucketRepositoryAdapter bucketRepositoryAdapter;
    private final SecretManagerInputPort secretManagerInputPort;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final ManagedBucketInfrastructureAdapter bucketInfrastructureAdapter;
    private final RbacService rbacService;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final SearchOperationAdapter searchOperationAdapter;

    private final List<BucketStorageAdapter> bucketsStorageAdapters;

    /** Hors constructeur (champ non final) : sert à supprimer comme système les secrets d'un bucket. */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    private BucketStorageAdapter getAdapter(Tenant tenant, Bucket bucket) {
        BucketStorageAdapter bucketStorageAdapter = this.bucketsStorageAdapters.stream()
                .filter(e -> e.isSupported(tenant, bucket))
                .findFirst()
                .orElseThrow(() -> {
                    // Lot L07 (F1.2) : un bucket GCP ou générique n'a pas d'adaptateur : 501 nommé (la fonction
                    // existe au contrat et elle est éteinte), pas un 400 de configuration du locataire. Azure
                    // a le sien depuis le 2026-10-27 (AzureBucketStorageAdapter).
                    Uri uri = bucket.getUri();
                    if (uri instanceof GcpUri || uri instanceof GenericUri) {
                        return new graal.systems.core.FeatureDisabledException("bucket." + (uri instanceof GcpUri ? "gcp" : "generic"));
                    }
                    return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                });
        return bucketStorageAdapter;
    }

    @Override
    public Mono<Bucket> createBucket(Tenant tenant, Bucket bucket) {
        // ADR 0096 : /bucket/create (plus /bucket/edit, qui ouvrait l'écriture dans TOUS les buckets du
        // locataire) ; sur le projet pour un bucket S3 existant qui lui est rattaché, sur le locataire seul
        // pour un bucket géré ; /project/edit pour rattacher. Le droit d'abord : rien n'est lu ni écrit avant.
        return DataResourceRights.doIfCanCreate(this.rbacService, tenant, CommonActions.BUCKET_CREATE,
                bucket.getUri() instanceof ManagedS3Uri, bucket.getLabels(), Mono.defer(() -> createBucketUnchecked(tenant, bucket)));
    }

    private Mono<Bucket> createBucketUnchecked(Tenant tenant, Bucket bucket) {
        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.BUCKETS_MAX, 1)
                                                        .flatMap(b -> {
                                                            if (b.getT1()) {
                                                                if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri) {
                                                                    // Prod, 2026-10-30 : tout se vérifie AVANT la première écriture (ligne du
                                                                    // bucket, secrets de clés). Sans `infrastructure_id`, le `bind(id, null)`
                                                                    // rendait « Parameter id is mandatory » ; une infrastructure inconnue
                                                                    // laissait la création continuer (`.then` après un vide) ; une infrastructure
                                                                    // sans métadonnées de stockage sortait en 500 dans l'adaptateur, bucket écrit.
                                                                    if (StringUtils.isBlank(managedS3Uri.getInfrastructureId())) {
                                                                        return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                                                                    }
                                                                    return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, managedS3Uri.getInfrastructureId())
                                                                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(managedS3Uri.getInfrastructureId())))
                                                                            .flatMap(i -> {
                                                                                if (i.getTarget() instanceof KubernetesTarget target) {
                                                                                    if ("kubernetes".equalsIgnoreCase(target.getType()) &&
                                                                                            "baremetal".equalsIgnoreCase(target.getSubtype())) {
                                                                                        ManagedBucketStorage.require(i);
                                                                                        ManagedBucketStorage.typeOf(i);
                                                                                        return Mono.just(bucket);
                                                                                    }
                                                                                }
                                                                                return Mono.error(StandardErrorCodes.MANAGED_BUCKET_ON_BAREMETAL.wrapAsException());
                                                                            })
                                                                            .then(Mono.defer(() -> internalCreateBucket(tenant, a, bucket)));
                                                                }
                                                                return internalCreateBucket(tenant, a, bucket);
                                                            }
                                                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("buckets", b.getT2(), b.getT3(), b.getT4()));
                                                        })
                                        .flatMap(p -> {
                                            // Assign to a real user, or assign from a client app and use owner
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                return this.rbacService.assignForCurrentUser(tenant, CommonRoles.BUCKET_OWNER, CommonActions.BUCKET, p.getId()).thenReturn(p);
                                            }
                                            log.debug("Assign for owner {}", bucket.getOwner());
                                            return this.rbacService.assign(
                                                    tenant,
                                                    CommonRoles.BUCKET_OWNER,
                                                    authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                    bucket.getOwner(),
                                                    CommonActions.BUCKET,
                                                    p.getId()
                                            ).thenReturn(p);
                                        })
                        );
    }

    private Mono<Bucket> internalCreateBucket(Tenant tenant, Authentication a, Bucket bucket) {
        if (bucket.getUri() == null) {
            // NPE sur getUri().getClass() → 500 (2026-10-05, NoServerErrorOnWritesTest) ; avant tout secret créé.
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("uri"));
        }
        Instant now = this.instantFactory.now();
        bucket.setUpdated(now);
        bucket.setCreated(now);
        bucket.setScope("user");
        bucket.setLocked(false);
        bucket.setId(UUID.randomUUID().toString());

        InternalAuthentication authentication = (InternalAuthentication) a;
        if (AuthenticationType.USER.equals(authentication.getType())) {
            bucket.setOwner(authentication.getUser().getId());
        } else if (AuthenticationType.CLIENT.equals(authentication.getType()) && StringUtils.isBlank(bucket.getOwner())) {
            return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
        }

        if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri) {
            String accessKey = tenant.getId() + "-" + bucket.getId();
            String secretKey = RandomStringUtils.randomAlphabetic(60);

            managedS3Uri.setPath("s3://" + bucket.getId());

            // Create secret for access and secret key
            Secret accessKeySecret = new Secret();
            accessKeySecret.setDescription("Access key for managed S3 bucket " + bucket.getName());
            accessKeySecret.setName("Access key for managed S3 bucket " + bucket.getName());
            accessKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64AccessKey = Base64.getEncoder().encodeToString(accessKey.getBytes(StandardCharsets.UTF_8));
            accessKeySecret.setData(b64AccessKey);

            Secret secretKeySecret = new Secret();
            secretKeySecret.setDescription("Secret key for managed S3 bucket " + bucket.getName());
            secretKeySecret.setName("Secret key for managed S3 bucket " + bucket.getName());
            secretKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64SecretKey = Base64.getEncoder().encodeToString(secretKey.getBytes(StandardCharsets.UTF_8));
            secretKeySecret.setData(b64SecretKey);

            return Mono.zip(
                            companionSecret(tenant, accessKeySecret),
                            companionSecret(tenant, secretKeySecret)
                    )
                    .flatMap(t2 -> {
                        managedS3Uri.setAccessKey(t2.getT1().getId());
                        managedS3Uri.setSecretKey(t2.getT2().getId());
                        return this.bucketRepositoryAdapter.createBucket(tenant, bucket)
                                .onErrorStop()
                                // Le stockage refuse (ou l'infrastructure ne sert pas) : la ligne et ses secrets
                                // partent, l'erreur d'origine est rendue. Avant (prod, 2026-10-30), un bucket géré
                                // restait en base sans bucket de stockage derrière.
                                .flatMap(b -> this.bucketInfrastructureAdapter.createManagedBucket(tenant, b, t2.getT1(), t2.getT2())
                                        .onErrorResume(e -> this.bucketRepositoryAdapter.deleteBucket(tenant, b.getId())
                                                .then(deleteCredentialSecrets(tenant, b))
                                                .onErrorResume(cleanup -> {
                                                    log.warn("Bucket géré {} non retiré après l'échec du stockage : {}", b.getId(), cleanup.toString());
                                                    return Mono.empty();
                                                })
                                                .then(Mono.<Bucket>error(e))))
                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BUCKETS_MAX, 1).thenReturn(p));
                    });
        } else if (bucket.getUri() instanceof S3Uri s3Uri) {
            // Create secret for access and secret key
            Secret accessKeySecret = new Secret();
            accessKeySecret.setDescription("Access key for S3 bucket " + bucket.getName());
            accessKeySecret.setName("Access key for S3 bucket " + bucket.getName());
            accessKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64AccessKey = Base64.getEncoder().encodeToString(s3Uri.getAccessKey().getBytes(StandardCharsets.UTF_8));
            accessKeySecret.setData(b64AccessKey);

            Secret secretKeySecret = new Secret();
            secretKeySecret.setDescription("Secret key for S3 bucket " + bucket.getName());
            secretKeySecret.setName("Secret key for S3 bucket " + bucket.getName());
            secretKeySecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64SecretKey = Base64.getEncoder().encodeToString(s3Uri.getSecretKey().getBytes(StandardCharsets.UTF_8));
            secretKeySecret.setData(b64SecretKey);

            return Mono.zip(
                            companionSecret(tenant, accessKeySecret),
                            companionSecret(tenant, secretKeySecret)
                    )
                    .flatMap(t2 -> {
                        s3Uri.setAccessKey(t2.getT1().getId());
                        s3Uri.setSecretKey(t2.getT2().getId());
                        return internalCreateAndIndexBucket(tenant, bucket);
                    });
        } else if (bucket.getUri() instanceof GcpUri gcpUri) {
            // Create secret for Service Account Credentials
            Secret serviceAccountCredentialsSecret = new Secret();
            serviceAccountCredentialsSecret.setDescription("Service Account Credentials for GCP bucket " + bucket.getName());
            serviceAccountCredentialsSecret.setName("Service Account Credentials for managed GCP bucket " + bucket.getName());
            serviceAccountCredentialsSecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64ServiceAccountCredentials = Base64.getEncoder().encodeToString(gcpUri.getServiceAccountCredentials().getBytes(StandardCharsets.UTF_8));
            serviceAccountCredentialsSecret.setData(b64ServiceAccountCredentials);

            return companionSecret(tenant, serviceAccountCredentialsSecret)
                    .flatMap(secret -> {
                        gcpUri.setServiceAccountCredentials(secret.getId());
                        return internalCreateAndIndexBucket(tenant, bucket);
                    });
        } else if (bucket.getUri() instanceof AzureUri azureUri) {
            // 2026-10-27 : tout est vérifié AVANT le premier secret écrit. Avant, un client_id absent
            // levait un NullPointerException (500) ; un chemin illisible n'était vu qu'à la première lecture.
            try {
                checkAzureDeclaration(azureUri);
            } catch (RuntimeException e) {
                return Mono.error(e);
            }
            if (StringUtils.isNotBlank(azureUri.getAccountKey())) {
                Secret accountKeySecret = new Secret();
                accountKeySecret.setDescription("Account key for Azure bucket " + bucket.getName());
                accountKeySecret.setName("Account key for Azure bucket " + bucket.getName());
                accountKeySecret.setLabels(Map.of("bucket", bucket.getId()));
                accountKeySecret.setData(Base64.getEncoder().encodeToString(azureUri.getAccountKey().strip().getBytes(StandardCharsets.UTF_8)));
                return companionSecret(tenant, accountKeySecret)
                        .flatMap(secret -> {
                            azureUri.setAccountKey(secret.getId());
                            return internalCreateAndIndexBucket(tenant, bucket);
                        });
            }
            // Create secret for client id and client secret
            Secret clientIdSecret = new Secret();
            clientIdSecret.setDescription("Client id for Azure bucket " + bucket.getName());
            clientIdSecret.setName("Client id for Azure bucket " + bucket.getName());
            clientIdSecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64ClientId = Base64.getEncoder().encodeToString(azureUri.getClientId().getBytes(StandardCharsets.UTF_8));
            clientIdSecret.setData(b64ClientId);

            Secret clientSecretSecret = new Secret();
            clientSecretSecret.setDescription("Client secret for Azure bucket " + bucket.getName());
            clientSecretSecret.setName("Client secret for Azure bucket " + bucket.getName());
            clientSecretSecret.setLabels(Map.of("bucket", bucket.getId()));
            String b64ClientSecret = Base64.getEncoder().encodeToString(azureUri.getClientSecret().getBytes(StandardCharsets.UTF_8));
            clientSecretSecret.setData(b64ClientSecret);

            return Mono.zip(
                            companionSecret(tenant, clientIdSecret),
                            companionSecret(tenant, clientSecretSecret)
                    )
                    .flatMap(t2 -> {
                        azureUri.setClientId(t2.getT1().getId());
                        azureUri.setClientSecret(t2.getT2().getId());
                        return internalCreateAndIndexBucket(tenant, bucket);
                    });
        }

        log.error("Unmanaged bucket type {}", bucket.getUri().getClass());
        return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
    }

    /**
     * Une déclaration Azure lisible ({@link AzureBlobLocation}) et UNE authentification : la clé du compte,
     * ou le principal de service complet (tenant, client, secret). 400 nommé sinon, jamais un 500.
     */
    static void checkAzureDeclaration(AzureUri uri) {
        try {
            AzureBlobLocation.parse(uri.getPath());
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException(e.getMessage());
        }
        boolean accountKey = StringUtils.isNotBlank(uri.getAccountKey());
        boolean servicePrincipal = StringUtils.isNotBlank(uri.getClientSecret());
        if (accountKey && servicePrincipal) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("give uri.account_key or a service principal (uri.client_secret), not both");
        }
        if (accountKey) {
            if (!AzureUri.isAccountKey(uri.getAccountKey())) {
                throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("uri.account_key is not a storage account key (base64)");
            }
            return;
        }
        for (Map.Entry<String, String> field : List.of(
                Map.entry("uri.tenant_id", Objects.toString(uri.getTenantId(), "")),
                Map.entry("uri.client_id", Objects.toString(uri.getClientId(), "")),
                Map.entry("uri.client_secret", Objects.toString(uri.getClientSecret(), "")))) {
            if (StringUtils.isBlank(field.getValue())) {
                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException(field.getKey() + " (or uri.account_key)");
            }
        }
        if (!AzureUri.isTenantId(uri.getTenantId().strip())) {
            throw StandardErrorCodes.BUCKET_INVALID.wrapAsException("uri.tenant_id must be a tenant GUID or domain name");
        }
        uri.setTenantId(uri.getTenantId().strip());
    }

    /**
     * Un secret de clés du bucket, créé comme SYSTÈME (ADR 0096) : le droit de créer le bucket suffit, il
     * n'exige pas en plus {@code /secret/create} sur le locataire — exigence cachée qui refusait la
     * création à un Data Engineer. Le secret porte le label {@code bucket} et part avec lui
     * ({@link #deleteCredentialSecrets}).
     */
    private Mono<Secret> companionSecret(Tenant tenant, Secret secret) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    private Mono<Bucket> internalCreateAndIndexBucket(Tenant tenant, Bucket bucket) {
        return this.bucketRepositoryAdapter.createBucket(tenant, bucket)
                .onErrorStop()
                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BUCKETS_MAX, 1).thenReturn(p));
    }

    @Override
    public Mono<Bucket> deleteBucketById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.BUCKET, id, CommonActions.BUCKET_DELETE,
                this.findBucketByBucketId(tenant, id)
                        .flatMap(b -> {
                            if (b.getUri() instanceof ManagedS3Uri) {
                                log.info("Delete managed bucket S3 {}/{}", b.getId(), b.getName());
                                return this.bucketInfrastructureAdapter.deleteManagedBucket(tenant, b)
                                        .thenReturn(b);
                            } else {
                                return Mono.just(b);
                            }
                        })
                        .flatMap(bucket -> this.bucketRepositoryAdapter.deleteBucket(tenant, id)
                                .then(this.searchOperationAdapter.delete(tenant, bucket))
                                .then(deleteCredentialSecrets(tenant, bucket))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.BUCKETS_MAX, -1))
                                .thenReturn(bucket)
                        ))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.BUCKET, deleted.getId()).thenReturn(deleted))
                // ADR 0108 : sa connexion de la plateforme aussi.
                .flatMap(deleted -> ManagedConnectionHooks.forget(this.managedConnections, tenant, graal.systems.system.ManagedResource.BUCKET, deleted.getId()).thenReturn(deleted));
    }

    /** La connexion de la plateforme de chaque bucket géré (ADR 0108) ; absente des tests qui construisent ce gestionnaire à la main. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedConnections(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections) {
        this.managedConnections = managedConnections;
    }

    /**
     * Les secrets de clés que la déclaration du bucket a créés (S3 : accès et secret ; Azure : client ; GCP :
     * compte de service) partent avec lui. Avant (dev, 2026-10-25), ils restaient orphelins dans les secrets
     * du locataire, valeur comprise. Supprimés comme système : qui a le droit de supprimer le bucket n'a pas
     * forcément `/secret/delete` sur eux. Un échec est journalisé, il ne remet pas le bucket.
     */
    private Mono<Void> deleteCredentialSecrets(Tenant tenant, Bucket bucket) {
        List<String> ids = new ArrayList<>();
        Uri uri = bucket.getUri();
        if (uri instanceof S3Uri s3Uri) {
            ids.add(s3Uri.getAccessKey());
            ids.add(s3Uri.getSecretKey());
        } else if (uri instanceof ManagedS3Uri managedS3Uri) {
            ids.add(managedS3Uri.getAccessKey());
            ids.add(managedS3Uri.getSecretKey());
        } else if (uri instanceof AzureUri azureUri) {
            ids.add(azureUri.getClientId());
            ids.add(azureUri.getClientSecret());
            ids.add(azureUri.getAccountKey());
        } else if (uri instanceof GcpUri gcpUri) {
            ids.add(gcpUri.getServiceAccountCredentials());
        }
        // Filtrer AVANT le Flux : un identifiant absent (Azure par clé de compte : ni client ni secret) est un
        // null, que Flux.fromIterable refuse (NPE → 500 au DELETE, dev, 2026-10-27).
        return Flux.fromStream(ids.stream().filter(StringUtils::isNotBlank))
                .concatMap(secretId -> SystemAuthentications.runAsSystem(
                                this.secretManagerInputPort.deleteSecretById(tenant, secretId), tenant.getId(), this.issuerOrigin)
                        .onErrorResume(e -> {
                            log.warn("Secret {} du bucket {} non supprimé : {}", secretId, bucket.getId(), e.toString());
                            return Mono.empty();
                        }))
                .then();
    }

    @Override
    public Mono<Bucket> updateBucket(Tenant tenant, Bucket oldBucket, Bucket newBucket) {
        try {
            checkImmutableUri(oldBucket, newBucket);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.BUCKET, oldBucket.getId(), CommonActions.BUCKET_EDIT,
                DataResourceRights.doIfCanAttach(this.rbacService, tenant, newBucket.getLabels(), oldBucket.getLabels(),
                        // defer : le dépôt n'est atteint qu'une fois les droits accordés.
                        // Un bucket MANAGÉ n'est réécrit qu'en base : rien ne reporte un PATCH sur l'infrastructure
                        // (ni quota — `setBucketQuota` est commenté à la création —, ni région). Ce qui désigne le
                        // bucket réel (chemin, clés, infrastructure) est donc immuable : checkImmutableUri.
                        Mono.defer(() -> this.bucketRepositoryAdapter.updateBucket(tenant, newBucket))
                                .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j)))
        );
    }

    /**
     * Revue de contrôle du 2026-09-30, point 1 (BLOQUANT) : un PATCH ne change ni le type d'URI, ni
     * {@code path}, ni {@code access_key}/{@code secret_key}. Ces deux derniers sont les IDENTIFIANTS des
     * secrets du bucket : les réécrire faisait pointer un bucket vers les secrets d'un autre, que le
     * low-code ouvrait ensuite sous l'authentification système. L'endpoint, lui, reste modifiable
     * (le seed le répare), et il est le seul à l'être parmi les champs d'accès.
     */
    static void checkImmutableUri(Bucket oldBucket, Bucket newBucket) {
        Uri before = oldBucket.getUri();
        Uri after = newBucket.getUri();
        if (before == null && after == null) {
            return;
        }
        if (before == null || after == null || !before.getClass().equals(after.getClass())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("The type of a bucket URI can not be changed");
        }
        if (!Objects.equals(before.getPath(), after.getPath())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.path can not be changed");
        }
        if (!Objects.equals(accessKeyOf(before), accessKeyOf(after)) || !Objects.equals(secretKeyOf(before), secretKeyOf(after))) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.access_key and uri.secret_key can not be changed");
        }
        // 2026-10-27 : la même règle pour les IDENTIFIANTS de secrets d'un bucket Azure ou GCP. Depuis qu'un
        // adaptateur Azure les ouvre au nom de la plateforme, les réécrire ferait servir à ce bucket la clé
        // ou le principal de service d'un autre.
        if (before instanceof AzureUri b && after instanceof AzureUri a
                && (!Objects.equals(b.getClientId(), a.getClientId()) || !Objects.equals(b.getClientSecret(), a.getClientSecret())
                || !Objects.equals(b.getAccountKey(), a.getAccountKey()))) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.client_id, uri.client_secret and uri.account_key can not be changed");
        }
        if (before instanceof GcpUri b && after instanceof GcpUri a && !Objects.equals(b.getServiceAccountCredentials(), a.getServiceAccountCredentials())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.service_account_credentials can not be changed");
        }
        // 2026-10-06 (l'ancien `TODO for managed bucket`) : la suppression d'un bucket managé ouvre l'infrastructure
        // NOMMÉE par la ligne, avec ses identifiants d'administration, et y vide puis supprime le bucket de ce nom
        // (MinioManagedBucketInfrastructureAdapter.deleteManagedBucket). Changer `infrastructure_id` par un PATCH
        // y faisait viser le bucket homonyme d'une AUTRE infrastructure — et la création ne l'y a jamais posé.
        if (before instanceof ManagedS3Uri b && after instanceof ManagedS3Uri a && !Objects.equals(b.getInfrastructureId(), a.getInfrastructureId())) {
            throw StandardErrorCodes.BUCKET_IMMUTABLE.wrapAsException("uri.infrastructure_id of a managed bucket can not be changed");
        }
    }

    private static String accessKeyOf(Uri uri) {
        return uri instanceof S3Uri s3 ? s3.getAccessKey() : uri instanceof ManagedS3Uri m ? m.getAccessKey() : null;
    }

    private static String secretKeyOf(Uri uri) {
        return uri instanceof S3Uri s3 ? s3.getSecretKey() : uri instanceof ManagedS3Uri m ? m.getSecretKey() : null;
    }

    @Override
    public Mono<Bucket> findBucketByBucketId(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.BUCKET, id, CommonActions.BUCKET_READ,
                this.bucketRepositoryAdapter.findBucketByBucketId(tenant, id)
                        .flatMap(enrichBucket(tenant))
        );
    }

    private Function<Bucket, Mono<? extends Bucket>> enrichBucket(Tenant tenant) {
        return bucket -> {
            // Lecture TOLÉRANTE (2026-10-30) : une infrastructure sans métadonnées (ou sans région) faisait tomber
            // en 500 la lecture du bucket et toute la liste `GET /buckets` qui le contient. Ce qui manque reste vide.
            if (bucket.getUri() instanceof ManagedS3Uri managedS3Uri && StringUtils.isNotBlank(managedS3Uri.getInfrastructureId())) {
                return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, managedS3Uri.getInfrastructureId())
                        .map(i -> {
                            managedS3Uri.setEndpoint(ManagedBucketStorage.endpointOf(i));
                            managedS3Uri.setRegion(ManagedBucketStorage.regionOf(i));
                            managedS3Uri.setPathStyleAccess(ManagedBucketStorage.pathStyleAccessOf(i));

                            return bucket;
                        })
                        .switchIfEmpty(Mono.just(bucket));
            }
            return Mono.just(bucket);
        };
    }

    @Override
    public Flux<Bucket> findBuckets(Tenant tenant) {
        return this.bucketRepositoryAdapter.findBucketsWithUserScope(tenant)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.BUCKET_READ))
                .flatMap(enrichBucket(tenant))
                ;
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths) {
        return getAdapter(tenant, bucket).deleteFiles(tenant, bucket, paths);
    }

    @Override
    public Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder) {
        return getAdapter(tenant, bucket).ensureFolder(tenant, bucket, folder);
    }

    @Override
    public Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        return Flux.defer(() -> getAdapter(tenant, bucket).listObjects(tenant, bucket, prefix, limit));
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, Bucket bucket, String path) {
        return getAdapter(tenant, bucket).getChildren(tenant, bucket, path);
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data) {
        return getAdapter(tenant, bucket).uploadFile(tenant, bucket, path, data);
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String id) {
        return getAdapter(tenant, bucket).downloadFile(tenant, bucket, id);
    }

    /** Mêmes droits que l'objet entier : le bucket a été lu sous {@code /bucket/read} ({@link #findBucketByBucketId}). */
    @Override
    public Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, Bucket bucket, String id, graal.systems.core.ByteRange range) {
        return getAdapter(tenant, bucket).downloadFile(tenant, bucket, id, range);
    }
}
