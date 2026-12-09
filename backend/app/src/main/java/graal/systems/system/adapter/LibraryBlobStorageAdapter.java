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

import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface LibraryBlobStorageAdapter {

    Flux<BlobMetadata> uploadLibrary(Tenant tenant, Flux<Blob> data);

    Mono<Blob> downloadBlob(Tenant tenant, String id);

    /** Une plage d'octets de la bibliothèque ; par défaut ignorée (l'objet entier, sans {@code Accept-Ranges}). */
    default Mono<graal.systems.core.BlobDownload> downloadBlob(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        return downloadBlob(tenant, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    boolean isSupported(Tenant tenant);

    Mono<Void> prepareLibraries(Tenant tenant);

    Mono<Void> deleteLibraryById(Tenant tenant, String id);

    Flux<BlobMetadata> findAllMetadata(Tenant tenant);

    Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id);

    Flux<BlobMetadata> findMetadataForIds(Tenant tenant, List<String> ids);
}
