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
import graal.systems.system.ModelVersion;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface ModelMetadataRepositoryAdapter {

    Mono<Model> createModel(Tenant tenant, Model runtime);

    Mono<Void> deleteModelById(Tenant tenant, String id);

    Mono<ModelVersion> findVersionByModelIdAndModelVersionId(Tenant tenant, String modelId, String modelVersionId);

    Mono<Page<Model>> findModels(Tenant tenant, Pageable pageable, Optional<String> name);

    Mono<Model> findModelById(Tenant tenant, String id);

    Mono<Page<ModelVersion>> findVersionsByModelId(Tenant tenant, String modelId, Pageable pageable, Optional<String> name);

    Mono<Void> deleteVersionByModelId(Tenant tenant, Model model, String versionId);

    Flux<Model> findAllModels(Tenant tenant);
}
