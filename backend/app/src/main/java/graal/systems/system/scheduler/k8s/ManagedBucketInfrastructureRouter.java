package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ManagedBucketInfrastructureAdapter;
import graal.systems.system.adapter.ManagedBucketStorageDriver;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Aiguille un bucket GÉRÉ vers le pilote du stockage de son infrastructure, par
 * {@code custom-blob-storage-type} ({@link ManagedBucketStorage#typeOf}) : {@code minio} (défaut, le comportement
 * d'avant) ou {@code ceph}.
 *
 * <p>2026-10-30 : dev et prod servent leur stockage objet par un <strong>RGW Ceph</strong>, qui ne parle pas
 * l'API d'administration MinIO ; un bucket géré y finissait en 400 {@code BUCKET_STORAGE_REFUSED} (#474). Le
 * pilote {@link CephManagedBucketInfrastructureAdapter} le crée désormais par l'administration RGW.</p>
 */
@Slf4j
@Service
public class ManagedBucketInfrastructureRouter implements ManagedBucketInfrastructureAdapter {

    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final Map<String, ManagedBucketStorageDriver> drivers;

    public ManagedBucketInfrastructureRouter(InfrastructureRepositoryAdapter infrastructureRepositoryAdapter,
                                             List<ManagedBucketStorageDriver> drivers) {
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
        this.drivers = drivers.stream().collect(Collectors.toUnmodifiableMap(ManagedBucketStorageDriver::storageType, Function.identity()));
    }

    @Override
    public Mono<Bucket> createManagedBucket(Tenant tenant, Bucket bucket, Secret accessKey, Secret secretKey) {
        ManagedS3Uri uri = (ManagedS3Uri) bucket.getUri();
        if (StringUtils.isBlank(uri.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, uri.getInfrastructureId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(uri.getInfrastructureId())))
                .flatMap(i -> Mono.fromSupplier(() -> driver(ManagedBucketStorage.typeOf(i), i.getId())))
                .flatMap(driver -> driver.createManagedBucket(tenant, bucket, accessKey, secretKey));
    }

    @Override
    public Mono<Void> deleteManagedBucket(Tenant tenant, Bucket bucket) {
        ManagedS3Uri uri = (ManagedS3Uri) bucket.getUri();
        if (StringUtils.isBlank(uri.getInfrastructureId())) {
            log.warn("Missing infrastructure for managed bucket {}", bucket.getId());
            return Mono.empty();
        }
        return this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, uri.getInfrastructureId())
                .flatMap(i -> {
                    ManagedBucketStorageDriver driver;
                    try {
                        driver = driver(ManagedBucketStorage.typeOf(i), i.getId());
                    } catch (InternalException e) {
                        // Un type inconnu n'a jamais pu porter ce bucket : refuser bloquerait la suppression de la ligne.
                        log.warn("Managed bucket {} : stockage non vidé, {}", bucket.getId(), e.getMessage());
                        return Mono.empty();
                    }
                    return driver.deleteManagedBucket(tenant, bucket);
                });
    }

    private ManagedBucketStorageDriver driver(String type, String infrastructureId) {
        ManagedBucketStorageDriver driver = this.drivers.get(type);
        if (driver == null) {
            throw graal.systems.core.SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException(
                    "infrastructure " + infrastructureId + " declares " + ManagedBucketStorage.TYPE + "=" + type + ", which has no driver");
        }
        return driver;
    }
}
