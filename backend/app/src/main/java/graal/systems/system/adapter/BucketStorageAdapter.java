package graal.systems.system.adapter;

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

public interface BucketStorageAdapter {

    boolean isSupported(Tenant tenant, Bucket bucket);

    Mono<Void> uploadFile(Tenant tenant, Bucket bucket, String path, Flux<Blob> data);

    Mono<Blob> downloadFile(Tenant tenant, Bucket bucket, String id);

    /**
     * Le téléchargement d'une plage d'octets ({@code range} nul : l'objet entier). Par défaut la plage est
     * IGNORÉE et l'objet part entier, sans {@code Accept-Ranges} (RFC 9110 le permet) : seul un adaptateur
     * qui sait borner la lecture au stockage la sert (S3, 2026-10-30).
     */
    default Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, Bucket bucket, String id, graal.systems.core.ByteRange range) {
        return downloadFile(tenant, bucket, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    Mono<Void> ensureFolder(Tenant tenant, Bucket bucket, String folder);

    Flux<File> getChildren(Tenant tenant, Bucket bucket, String path);

    Mono<Void> deleteFiles(Tenant tenant, Bucket bucket, List<String> paths);

    /**
     * Les objets sous {@code prefix} (récursivement, sans délimiteur), au plus {@code limit}, clés
     * RELATIVES au bucket (2026-10-10 : le capteur des déclencheurs sur arrivée de fichier). Une seule
     * page, aucune lecture d'en-tête par objet.
     */
    default Flux<graal.systems.system.StoredObject> listObjects(Tenant tenant, Bucket bucket, String prefix, int limit) {
        return Flux.error(new graal.systems.core.FeatureDisabledException("bucket-listing/" + (bucket.getUri() == null ? "?" : bucket.getUri().getClass().getSimpleName())));
    }
}
