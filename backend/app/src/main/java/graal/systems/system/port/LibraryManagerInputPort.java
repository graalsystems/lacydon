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

import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface LibraryManagerInputPort {

    Mono<Void> prepareLibraries(Tenant tenant);

    Flux<BlobMetadata> findAllMetadata(Tenant tenant);

    Mono<Blob> downloadLibrary(Tenant tenant, String id);

    /** {@link #downloadLibrary(Tenant, String)} pour une plage d'octets ({@code null} : l'objet entier). */
    default Mono<graal.systems.core.BlobDownload> downloadLibrary(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        return downloadLibrary(tenant, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id);

    Flux<BlobMetadata> findMetadataForIds(Tenant tenant, List<String> ids);

    Mono<Void> deleteLibraryById(Tenant tenant, String id);

    Flux<BlobMetadata> uploadLibrary(Tenant tenant, Flux<Blob> data);
}
