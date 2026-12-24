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
import graal.systems.system.Model;
import graal.systems.system.ModelVersion;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * The model registry (F7.2, ADR 0042): MLflow's registry, seen through the {@code /api/v1} API.
 *
 * <p>Permissions are those of the experiments of the owning PROJECT (the same as the proxy
 * {@code /mlflow/<tenant>/<project>/**}): read = {@code /experiment/read}, create and modify a
 * model or a version = {@code /experiment/edit}, delete = {@code /experiment/delete}. A model
 * one cannot read is ABSENT ({@code Mono.empty()}, 404 at the handler), never a 403: no
 * existence oracle.</p>
 *
 * <p>It is also the entry point of serving (F7.4): {@link #findModelVersion} returns the source and
 * state of a version, {@link #downloadModel} its artifacts as a zip archive.</p>
 */
public interface ModelManagerInputPort {

    Mono<Void> prepareModels(Tenant tenant);

    Mono<Page<Model>> findModels(Tenant tenant, Pageable pageRequest, Optional<String> name);

    /** The model {@code <project>.<name>}, if it exists and the caller can read it. */
    Mono<Model> findModelById(Tenant tenant, String id);

    /** {@code name} and {@code project_id} mandatory; the project must exist in the tenant. */
    Mono<Model> createModel(Tenant tenant, Model model);

    /** Rename, describe, tag; the project does not change. */
    Mono<Model> updateModel(Tenant tenant, Model current, Model wanted);

    Mono<Model> deleteModelById(Tenant tenant, String id);

    Mono<Page<ModelVersion>> findVersionsByModelId(Tenant tenant, String modelId, Pageable pageable, Optional<String> name);

    /** A version (MLflow number), if the caller can read its model. */
    Mono<ModelVersion> findModelVersion(Tenant tenant, String modelId, String versionId);

    /** {@code source} mandatory, FROM the model's project; MLflow assigns the number. */
    Mono<ModelVersion> createModelVersion(Tenant tenant, Model model, ModelVersion version);

    /** Description, stage, aliases, tags; source and run do not change. */
    Mono<ModelVersion> updateModelVersion(Tenant tenant, Model model, ModelVersion current, ModelVersion wanted);

    Mono<Blob> downloadModel(Tenant tenant, String id, String versionId);

    Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id, String versionId);

    Mono<ModelVersion> deleteVersionByModelId(Tenant tenant, Model model, String versionId);

}
