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
import graal.systems.system.File;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface DataManagerInputPort {

    Mono<Void> prepareDatalake(Tenant tenant);

    Mono<Void> ensureFolder(Tenant tenant, String folder);

    Flux<File> getChildren(Tenant tenant, String path);

    Mono<Void> uploadFile(Tenant tenant, String path, Flux<Blob> data);

    Mono<Blob> downloadFile(Tenant tenant, String id);

    /** {@link #downloadFile(Tenant, String)} pour une plage d'octets ({@code null} : le fichier entier, 2026-10-31). */
    default Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        return downloadFile(tenant, id).map(blob -> new graal.systems.core.BlobDownload.Whole(blob, false));
    }

    Mono<Void> deleteFiles(Tenant tenant, List<String> paths);
}
