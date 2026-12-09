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

import graal.systems.system.Project;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface ProjectBlobStorageAdapter {

    Mono<BlobMetadata> uploadBanner(Tenant tenant, Project project, Mono<Blob> data);

    Mono<Blob> downloadBanner(Tenant tenant, Project project, String name, String size);

    boolean isSupported(Tenant tenant);

    Mono<Void> deleteBanners(Tenant tenant, String id);

    Mono<Void> prepareProjects(Tenant tenant);
}
