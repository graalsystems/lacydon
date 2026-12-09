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
 * Le registre de modèles (F7.2, ADR 0042) : le registre de MLflow, vu par l'API {@code /api/v1}.
 *
 * <p>Droits, ceux des expériences du PROJET propriétaire (les mêmes que le proxy
 * {@code /mlflow/<locataire>/<projet>/**}) : lire = {@code /experiment/read}, créer et modifier un
 * modèle ou une version = {@code /experiment/edit}, supprimer = {@code /experiment/delete}. Un modèle
 * qu'on ne peut pas lire est ABSENT ({@code Mono.empty()}, 404 au handler), jamais un 403 : pas
 * d'oracle d'existence.</p>
 *
 * <p>C'est aussi le point d'entrée du serving (F7.4) : {@link #findModelVersion} rend la source et
 * l'état d'une version, {@link #downloadModel} ses artefacts en archive zip.</p>
 */
public interface ModelManagerInputPort {

    Mono<Void> prepareModels(Tenant tenant);

    Mono<Page<Model>> findModels(Tenant tenant, Pageable pageRequest, Optional<String> name);

    /** Le modèle {@code <projet>.<nom>}, s'il existe et si l'appelant peut le lire. */
    Mono<Model> findModelById(Tenant tenant, String id);

    /** {@code name} et {@code project_id} obligatoires ; le projet doit exister dans le locataire. */
    Mono<Model> createModel(Tenant tenant, Model model);

    /** Renommer, décrire, étiqueter ; le projet ne change pas. */
    Mono<Model> updateModel(Tenant tenant, Model current, Model wanted);

    Mono<Model> deleteModelById(Tenant tenant, String id);

    Mono<Page<ModelVersion>> findVersionsByModelId(Tenant tenant, String modelId, Pageable pageable, Optional<String> name);

    /** Une version (numéro MLflow), si l'appelant peut lire son modèle. */
    Mono<ModelVersion> findModelVersion(Tenant tenant, String modelId, String versionId);

    /** {@code source} obligatoire, DU projet du modèle ; MLflow attribue le numéro. */
    Mono<ModelVersion> createModelVersion(Tenant tenant, Model model, ModelVersion version);

    /** Description, étape, alias, étiquettes ; source et run ne changent pas. */
    Mono<ModelVersion> updateModelVersion(Tenant tenant, Model model, ModelVersion current, ModelVersion wanted);

    Mono<Blob> downloadModel(Tenant tenant, String id, String versionId);

    Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id, String versionId);

    Mono<ModelVersion> deleteVersionByModelId(Tenant tenant, Model model, String versionId);

}
