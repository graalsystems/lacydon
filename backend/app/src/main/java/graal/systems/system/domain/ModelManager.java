package graal.systems.system.domain;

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
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Model;
import graal.systems.system.ModelVersion;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ModelRegistryAdapter;
import graal.systems.system.port.ModelManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Le registre de modèles (F7.2) : celui de MLflow, par le port {@link ModelRegistryAdapter} (ADR 0042).
 * Ce gestionnaire porte les DROITS, que l'adaptateur ignore : ceux des expériences du projet
 * propriétaire, comme le proxy {@code /mlflow/<locataire>/<projet>/**} — lire {@code /experiment/read},
 * créer et modifier {@code /experiment/edit}, supprimer {@code /experiment/delete}.
 *
 * <p>Un modèle se désigne par {@code <projet>.<nom>} (l'identifiant d'un projet ne porte pas de point).
 * Ce qu'on ne peut pas lire est absent (404 au handler) ; ce qu'on lit sans pouvoir l'écrire est refusé
 * (403). Remplace le registre MAISON coupé le 2026-10-02 (dette 56 de {@code backend/CLAUDE.md}) : il
 * n'avait jamais fonctionné et ne vérifiait aucun droit.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelManager implements ModelManagerInputPort {

    /** Étapes d'une version (MLflow {@code current_stage}). */
    static final List<String> STAGES = List.of("None", "Staging", "Production", "Archived");
    static final int NAME_MAX = 256;
    static final Set<Character> FORBIDDEN_IN_NAME = Set.of('/', ':', '\\', '%');

    private final ModelRegistryAdapter registry;
    private final RbacService rbac;
    private final ProjectManagerInputPort projects;

    /** Rien à préparer : le registre vit dans MLflow (appelé à la création d'un locataire, qui ne doit pas échouer). */
    @Override
    public Mono<Void> prepareModels(Tenant tenant) {
        return Mono.empty();
    }

    // --- lectures --------------------------------------------------------------------------------

    @Override
    public Mono<Page<Model>> findModels(Tenant tenant, Pageable pageable, Optional<String> name) {
        String wanted = name.map(n -> n.trim().toLowerCase(Locale.ROOT)).filter(n -> !n.isEmpty()).orElse(null);
        return this.registry.findModels(tenant)
                .filter(model -> wanted == null || model.getName().toLowerCase(Locale.ROOT).contains(wanted))
                .filterWhen(model -> can(tenant, model.getProjectId(), CommonActions.EXPERIMENT_READ))
                .collectList()
                .map(all -> {
                    int from = (int) Math.min(pageable.getOffset(), all.size());
                    int to = Math.min(from + pageable.getPageSize(), all.size());
                    return new PageImpl<>(all.subList(from, to), pageable, all.size());
                });
    }

    @Override
    public Mono<Model> findModelById(Tenant tenant, String id) {
        return readable(tenant, id);
    }

    @Override
    public Mono<Page<ModelVersion>> findVersionsByModelId(Tenant tenant, String modelId, Pageable pageable, Optional<String> name) {
        return readable(tenant, modelId)
                .flatMap(model -> this.registry.findVersions(tenant, model)
                        .filter(version -> name.map(String::trim).filter(n -> !n.isEmpty()).map(n -> n.equals(version.getName())).orElse(true))
                        .collectList()
                        .map(all -> {
                            int from = (int) Math.min(pageable.getOffset(), all.size());
                            int to = Math.min(from + pageable.getPageSize(), all.size());
                            return (Page<ModelVersion>) new PageImpl<>(all.subList(from, to), pageable, all.size());
                        }));
    }

    @Override
    public Mono<ModelVersion> findModelVersion(Tenant tenant, String modelId, String versionId) {
        return readable(tenant, modelId).flatMap(model -> this.registry.findVersion(tenant, model, versionId));
    }

    @Override
    public Mono<Blob> downloadModel(Tenant tenant, String id, String versionId) {
        return readable(tenant, id).flatMap(model -> this.registry.findVersion(tenant, model, versionId)
                .flatMap(version -> this.registry.downloadArtifacts(tenant, model, version)));
    }

    @Override
    public Mono<BlobMetadata> findMetadataForId(Tenant tenant, String id, String versionId) {
        return readable(tenant, id).flatMap(model -> this.registry.findVersion(tenant, model, versionId)
                .flatMap(version -> this.registry.artifactsMetadata(tenant, model, version)));
    }

    // --- écritures -------------------------------------------------------------------------------

    @Override
    public Mono<Model> createModel(Tenant tenant, Model model) {
        if (model.getProjectId() == null || model.getProjectId().isBlank()) {
            // Le droit AVANT la validation (RightBeforeValidationTest, WritesRequireAPermissionTest) : sans
            // projet, c'est le droit porté par le locataire qui décide entre 403 et 400.
            return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.EXPERIMENT_EDIT),
                    Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("project_id")));
        }
        String projectId = model.getProjectId().trim();
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, projectId, CommonActions.EXPERIMENT_EDIT),
                Mono.defer(() -> {
                    InternalException invalid = checkName(model.getName());
                    if (invalid != null) {
                        return Mono.error(invalid);
                    }
                    InternalException labels = checkLabels(model.getLabels());
                    if (labels != null) {
                        return Mono.error(labels);
                    }
                    return this.projects.findProjectById(tenant, projectId)
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.PROJECT_NOT_FOUND.wrapAsException(projectId)))
                            .flatMap(project -> {
                                Model wanted = new Model();
                                wanted.setProjectId(project.getId());
                                wanted.setName(model.getName().trim());
                                wanted.setDescription(model.getDescription());
                                wanted.setLabels(model.getLabels());
                                return this.registry.createModel(tenant, wanted);
                            });
                }));
    }

    @Override
    public Mono<Model> updateModel(Tenant tenant, Model current, Model wanted) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, current.getProjectId(), CommonActions.EXPERIMENT_EDIT),
                Mono.defer(() -> {
                    if (!Objects.equals(current.getProjectId(), wanted.getProjectId()) || !Objects.equals(current.getId(), wanted.getId())) {
                        return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException("id and project_id can not be changed"));
                    }
                    InternalException invalid = checkName(wanted.getName());
                    if (invalid == null) {
                        invalid = checkLabels(wanted.getLabels());
                    }
                    return invalid != null ? Mono.error(invalid) : this.registry.updateModel(tenant, current, wanted);
                }));
    }

    @Override
    public Mono<Model> deleteModelById(Tenant tenant, String id) {
        return readable(tenant, id).flatMap(model ->
                this.rbac.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, model.getProjectId(), CommonActions.EXPERIMENT_DELETE),
                        this.registry.deleteModel(tenant, model).thenReturn(model)));
    }

    @Override
    public Mono<ModelVersion> createModelVersion(Tenant tenant, Model model, ModelVersion version) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, model.getProjectId(), CommonActions.EXPERIMENT_EDIT),
                Mono.defer(() -> {
                    ModelVersion wanted = new ModelVersion();
                    wanted.setSource(firstNonBlank(version.getSource(), metadataText(version, "source")));
                    wanted.setRunId(firstNonBlank(version.getRunId(), metadataText(version, "run_id")));
                    wanted.setDescription(version.getDescription());
                    wanted.setMetadata(version.getMetadata());
                    String stage = firstNonBlank(version.getStage(), metadataText(version, "stage"));
                    if (wanted.getSource() == null) {
                        return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("source"));
                    }
                    if (stage != null) {
                        String normalized = stage(stage);
                        if (normalized == null) {
                            return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException("unknown stage '%s' (%s)".formatted(stage, STAGES)));
                        }
                        wanted.setStage(normalized);
                    }
                    return this.registry.createVersion(tenant, model, wanted);
                }));
    }

    @Override
    public Mono<ModelVersion> updateModelVersion(Tenant tenant, Model model, ModelVersion current, ModelVersion wanted) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, model.getProjectId(), CommonActions.EXPERIMENT_EDIT),
                Mono.defer(() -> {
                    if (!Objects.equals(current.getId(), wanted.getId())
                            || !Objects.equals(current.getSource(), wanted.getSource())
                            || !Objects.equals(current.getRunId(), wanted.getRunId())) {
                        return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException("id, source and run_id of a version can not be changed"));
                    }
                    ModelVersion target = new ModelVersion();
                    target.setId(current.getId());
                    target.setDescription(wanted.getDescription());
                    target.setAliases(wanted.getAliases());
                    target.setMetadata(wanted.getMetadata());
                    // L'étape vient du champ, ou de la convention de la console (`metadata.stage`) si
                    // seule celle-ci a changé.
                    String stage = !Objects.equals(current.getStage(), wanted.getStage()) ? wanted.getStage()
                            : !Objects.equals(metadataText(current, "stage"), metadataText(wanted, "stage")) ? metadataText(wanted, "stage")
                            : current.getStage();
                    if (stage != null) {
                        String normalized = stage(stage);
                        if (normalized == null) {
                            return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException("unknown stage '%s' (%s)".formatted(stage, STAGES)));
                        }
                        target.setStage(normalized);
                    }
                    if (target.getAliases() != null) {
                        for (String alias : target.getAliases()) {
                            if (alias == null || !alias.matches("[A-Za-z][A-Za-z0-9_-]{0,254}") || alias.equalsIgnoreCase("latest")) {
                                return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException("invalid alias '%s'".formatted(alias)));
                            }
                        }
                    }
                    return this.registry.updateVersion(tenant, model, current, target);
                }));
    }

    @Override
    public Mono<ModelVersion> deleteVersionByModelId(Tenant tenant, Model model, String versionId) {
        return this.registry.findVersion(tenant, model, versionId)
                .flatMap(version -> this.rbac.doIfPermission(tenant,
                        Scope.of(CommonActions.PROJECT, model.getProjectId(), CommonActions.EXPERIMENT_DELETE),
                        this.registry.deleteVersion(tenant, model, versionId).thenReturn(version)));
    }

    // --- règles ----------------------------------------------------------------------------------

    /** Le modèle {@code <projet>.<nom>} si l'appelant peut le LIRE ; vide sinon (pas d'oracle). */
    private Mono<Model> readable(Tenant tenant, String id) {
        if (id == null) {
            return Mono.empty();
        }
        int dot = id.indexOf('.');
        if (dot <= 0 || dot == id.length() - 1) {
            return Mono.empty();
        }
        String projectId = id.substring(0, dot);
        String name = id.substring(dot + 1);
        return can(tenant, projectId, CommonActions.EXPERIMENT_READ)
                .flatMap(allowed -> allowed ? this.registry.findModel(tenant, projectId, name) : Mono.empty());
    }

    private Mono<Boolean> can(Tenant tenant, String projectId, String permission) {
        if (projectId == null || projectId.isBlank()) {
            return Mono.just(false);
        }
        return this.rbac.hasPermission(tenant, Scope.of(CommonActions.PROJECT, projectId, permission));
    }

    static InternalException checkName(String name) {
        if (name == null || name.isBlank()) {
            return StandardErrorCodes.MISSING_PARAMETER.wrapAsException("name");
        }
        String trimmed = name.trim();
        if (trimmed.length() > NAME_MAX) {
            return StandardErrorCodes.MODEL_INVALID.wrapAsException("name longer than %d characters".formatted(NAME_MAX));
        }
        for (char c : trimmed.toCharArray()) {
            if (FORBIDDEN_IN_NAME.contains(c) || Character.isISOControl(c)) {
                return StandardErrorCodes.MODEL_INVALID.wrapAsException("name can not contain '/', ':', '\\', '%' nor control characters");
            }
        }
        return null;
    }

    static InternalException checkLabels(java.util.Map<String, String> labels) {
        if (labels == null) {
            return null;
        }
        for (String key : labels.keySet()) {
            if (key == null || key.isBlank() || key.startsWith("graal.") || key.startsWith("mlflow.")) {
                return StandardErrorCodes.MODEL_INVALID.wrapAsException("labels 'graal.*' and 'mlflow.*' are reserved");
            }
        }
        return null;
    }

    /** L'étape au nom de MLflow, casse ignorée ; {@code null} si inconnue. */
    static String stage(String value) {
        return STAGES.stream().filter(s -> s.equalsIgnoreCase(value.trim())).findFirst().orElse(null);
    }

    private static String metadataText(ModelVersion version, String key) {
        Object value = version.getMetadata() == null ? null : version.getMetadata().any().get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first.trim() : second;
    }
}
