package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The store of the model registry (ADR 0042): MLflow's registry, shared with the
 * {@code /mlflow/<tenant>/<project>/**} proxy. A graal model IS the MLflow registered model
 * {@code <tenant>.<project>.<name>}; a version IS the MLflow version (number assigned by MLflow).
 *
 * <p>This port checks NO permission: that is the role of {@code ModelManager}. It only guarantees
 * ownership (a model of another tenant or another project is absent) and that a version is only
 * created from a source OF the project (run, served artifact, logged model) — the same rule as
 * the proxy.</p>
 *
 * <p>Reads: {@code Mono.empty()} when the resource does not exist (or does not belong to the project).
 * Server absent or unreachable: error ({@code FeatureDisabledException} "mlflow" when no
 * server is configured, {@code ServiceUnavailableException} when it does not answer).</p>
 */
public interface ModelRegistryAdapter {

    /** The tenant's models, all projects together, sorted by name (permission filtering is done in the domain). */
    Flux<Model> findModels(Tenant tenant);

    Mono<Model> findModel(Tenant tenant, String projectId, String name);

    /** {@code model.projectId} and {@code model.name} set; returns the model as MLflow recorded it. */
    Mono<Model> createModel(Tenant tenant, Model model);

    /** Renaming, description, tags: what differs between {@code current} and {@code wanted}. */
    Mono<Model> updateModel(Tenant tenant, Model current, Model wanted);

    Mono<Void> deleteModel(Tenant tenant, Model model);

    /** The versions of a model, from newest to oldest. */
    Flux<ModelVersion> findVersions(Tenant tenant, Model model);

    Mono<ModelVersion> findVersion(Tenant tenant, Model model, String version);

    /**
     * {@code version.source} mandatory, from the model's project; {@code runId}, {@code description}, {@code stage}
     * optional.
     */
    Mono<ModelVersion> createVersion(Tenant tenant, Model model, ModelVersion version);

    /** Description, stage, alias, tags ({@code metadata.tags}): what differs. */
    Mono<ModelVersion> updateVersion(Tenant tenant, Model model, ModelVersion current, ModelVersion wanted);

    Mono<Void> deleteVersion(Tenant tenant, Model model, String version);

    /** The version's artifacts: archive name, cumulative file size, type {@code application/zip}. */
    Mono<BlobMetadata> artifactsMetadata(Tenant tenant, Model model, ModelVersion version);

    /** The version's artifacts, as a zip archive produced as a stream. */
    Mono<Blob> downloadArtifacts(Tenant tenant, Model model, ModelVersion version);
}
