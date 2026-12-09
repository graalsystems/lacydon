package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import reactor.core.publisher.Mono;

/**
 * Un stockage objet capable de porter des buckets GÉRÉS, pour UN type de stockage
 * ({@code custom-blob-storage-type} des métadonnées de l'infrastructure, voir
 * {@link graal.systems.system.ManagedBucketStorage#typeOf}).
 *
 * <p>Interface distincte de {@link ManagedBucketInfrastructureAdapter} exprès : ce dernier n'a qu'une
 * implémentation, l'aiguilleur, que {@code BucketManager} reçoit ; les pilotes ne sont pas candidats à
 * son injection.</p>
 */
public interface ManagedBucketStorageDriver {

    /** La valeur de {@code custom-blob-storage-type} que ce pilote sert (en minuscules). */
    String storageType();

    Mono<Bucket> createManagedBucket(Tenant tenant, Bucket bucket, Secret accessKey, Secret secretKey);

    Mono<Void> deleteManagedBucket(Tenant tenant, Bucket bucket);
}
