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
 * Le magasin du registre de modèles (ADR 0042) : le registre de MLflow, partagé avec le proxy
 * {@code /mlflow/<locataire>/<projet>/**}. Un modèle graal EST le modèle enregistré MLflow
 * {@code <locataire>.<projet>.<nom>} ; une version EST la version MLflow (numéro attribué par MLflow).
 *
 * <p>Ce port ne contrôle AUCUN droit : c'est le rôle de {@code ModelManager}. Il garantit seulement
 * l'appartenance (un modèle d'un autre locataire ou d'un autre projet est absent) et qu'une version ne
 * se crée que depuis une source DU projet (run, artefact servi, modèle journalisé) — la même règle que
 * le proxy.</p>
 *
 * <p>Lectures : {@code Mono.empty()} quand la ressource n'existe pas (ou n'appartient pas au projet).
 * Serveur absent ou injoignable : erreur ({@code FeatureDisabledException} « mlflow » quand aucun
 * serveur n'est configuré, {@code ServiceUnavailableException} quand il ne répond pas).</p>
 */
public interface ModelRegistryAdapter {

    /** Les modèles du locataire, tous projets confondus, triés par nom (le filtrage par droit est au domaine). */
    Flux<Model> findModels(Tenant tenant);

    Mono<Model> findModel(Tenant tenant, String projectId, String name);

    /** {@code model.projectId} et {@code model.name} posés ; rend le modèle tel que MLflow l'a enregistré. */
    Mono<Model> createModel(Tenant tenant, Model model);

    /** Renommage, description, étiquettes : ce qui diffère entre {@code current} et {@code wanted}. */
    Mono<Model> updateModel(Tenant tenant, Model current, Model wanted);

    Mono<Void> deleteModel(Tenant tenant, Model model);

    /** Les versions d'un modèle, de la plus récente à la plus ancienne. */
    Flux<ModelVersion> findVersions(Tenant tenant, Model model);

    Mono<ModelVersion> findVersion(Tenant tenant, Model model, String version);

    /** {@code version.source} obligatoire, du projet du modèle ; {@code runId}, {@code description}, {@code stage} facultatifs. */
    Mono<ModelVersion> createVersion(Tenant tenant, Model model, ModelVersion version);

    /** Description, étape, alias, étiquettes ({@code metadata.tags}) : ce qui diffère. */
    Mono<ModelVersion> updateVersion(Tenant tenant, Model model, ModelVersion current, ModelVersion wanted);

    Mono<Void> deleteVersion(Tenant tenant, Model model, String version);

    /** Les artefacts de la version : nom de l'archive, taille cumulée des fichiers, type {@code application/zip}. */
    Mono<BlobMetadata> artifactsMetadata(Tenant tenant, Model model, ModelVersion version);

    /** Les artefacts de la version, en une archive zip produite en flux. */
    Mono<Blob> downloadArtifacts(Tenant tenant, Model model, ModelVersion version);
}
