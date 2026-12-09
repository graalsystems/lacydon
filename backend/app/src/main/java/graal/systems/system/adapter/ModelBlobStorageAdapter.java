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

import graal.systems.system.Model;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface ModelBlobStorageAdapter {

    Flux<BlobMetadata> uploadModel(Tenant tenant, Model model, String versionId, Flux<Blob> data);

    Mono<Blob> downloadBlob(Tenant tenant, String id, String versionId);

    boolean isSupported(Tenant tenant);

    Mono<Void> prepareModels(Tenant tenant);

    Mono<BlobMetadata> findMetadataForId(Tenant tenant, String s, String id);

    Mono<Void> createModel(Tenant tenant, Model model);

    Mono<Void> deleteModelById(Tenant tenant, Model model);

    Mono<Void> deleteVersionByModelId(Tenant tenant, Model model, String versionId);
}
