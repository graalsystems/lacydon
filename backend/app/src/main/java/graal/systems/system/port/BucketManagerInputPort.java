package graal.systems.system.port;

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

import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface BucketManagerInputPort {


    Mono<Bucket> createBucket(Tenant tenant, Bucket bucket);

    Mono<Bucket> deleteBucketById(Tenant tenant, String id);

    Mono<Bucket> updateBucket(Tenant tenant, Bucket oldBucket, Bucket newBucket);

    Mono<Bucket> findBucketByBucketId(Tenant tenant, String id);

    Flux<Bucket> findBuckets(Tenant tenant);

    Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder);

    Flux<File> getChildren(Tenant tenant, Bucket bucket, String path);

    Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data);

    Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String id);

    /** {@link #downloadFile(Tenant, Bucket, String)} pour une plage d'octets ({@code null} : l'objet entier). */
    default Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, Bucket bucket, String id, graal.systems.core.ByteRange range) {
        return downloadFile(tenant, bucket, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths);

    /** Les objets sous un préfixe (le capteur des déclencheurs, sous l'identité système ; aucun droit vérifié ici). */
    Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit);

}
