package graal.systems.system.mlflow;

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
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Model;
import graal.systems.system.ModelVersion;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ModelRegistryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Le registre de modèles de graal sur celui de MLflow (ADR 0042), avec les conventions du proxy
 * {@code /mlflow/<locataire>/<projet>/**} : un modèle est le modèle enregistré
 * {@code <locataire>.<projet>.<nom>}, porte les tags imposés {@value MlflowNames#TAG_TENANT} et
 * {@value MlflowNames#TAG_PROJECT}, et une version ne naît que d'une source DU projet. Ce que le
 * client {@code mlflow} enregistre par le proxy se voit donc ici, et inversement.
 */
@Slf4j
public class MlflowModelRegistryAdapter implements ModelRegistryAdapter {

    /** Au plus ce nombre de modèles lus pour un locataire (10 pages de 1 000). */
    static final int MAX_MODELS = 10_000;
    static final int PAGE = 1_000;
    static final int MAX_VERSIONS = 1_000;

    private final MlflowClient mlflow;
    private final MlflowOwnership ownership;
    private final long maxArtifactBytes;
    private final int maxArtifactFiles;

    public MlflowModelRegistryAdapter(MlflowClient mlflow, MlflowOwnership ownership, long maxArtifactBytes, int maxArtifactFiles) {
        this.mlflow = mlflow;
        this.ownership = ownership;
        this.maxArtifactBytes = maxArtifactBytes;
        this.maxArtifactFiles = maxArtifactFiles;
    }

    // --- modèles -----------------------------------------------------------------------------

    @Override
    public Flux<Model> findModels(Tenant tenant) {
        String filter = "name LIKE " + MlflowNames.literal(tenant.getId() + ".%") + " AND " + MlflowNames.tagEquals(MlflowNames.TAG_TENANT, tenant.getId());
        return pages("registered-models/search", filter, "registered_models", MAX_MODELS)
                .concatMap(node -> Mono.justOrEmpty(toModel(tenant, node)))
                .sort(Comparator.comparing(Model::getName, Comparator.nullsLast(String::compareTo)));
    }

    @Override
    public Mono<Model> findModel(Tenant tenant, String projectId, String name) {
        return registeredModel(tenant, projectId, name).flatMap(node -> Mono.justOrEmpty(toModel(tenant, node)));
    }

    private Mono<JsonNode> registeredModel(Tenant tenant, String projectId, String name) {
        return found(this.mlflow.get("registered-models/get", Map.of("name", MlflowNames.registered(tenant.getId(), projectId, name))))
                .map(response -> response.path("registered_model"))
                .filter(node -> projectId.equals(MlflowNames.tag(node, MlflowNames.TAG_PROJECT))
                        && tenant.getId().equals(MlflowNames.tag(node, MlflowNames.TAG_TENANT)));
    }

    @Override
    public Mono<Model> createModel(Tenant tenant, Model model) {
        ObjectNode body = this.mlflow.object();
        body.put("name", MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName()));
        if (model.getDescription() != null) {
            body.put("description", model.getDescription());
        }
        ArrayNode tags = body.putArray("tags");
        if (model.getLabels() != null) {
            model.getLabels().forEach((key, value) -> tags.addObject().put("key", key).put("value", value));
        }
        tags.addObject().put("key", MlflowNames.TAG_TENANT).put("value", tenant.getId());
        tags.addObject().put("key", MlflowNames.TAG_PROJECT).put("value", model.getProjectId());
        return this.mlflow.post("registered-models/create", body)
                .onErrorMap(MlflowClient.MlflowError.class, e -> e.alreadyExists()
                        ? StandardErrorCodes.MODEL_INVALID.wrapAsException("a model named '%s' already exists in this project".formatted(model.getName()))
                        : invalid(e))
                .then(Mono.defer(() -> findModel(tenant, model.getProjectId(), model.getName())));
    }

    @Override
    public Mono<Model> updateModel(Tenant tenant, Model current, Model wanted) {
        String name = MlflowNames.registered(tenant.getId(), current.getProjectId(), current.getName());
        Mono<Void> steps = Mono.empty();
        if (!Objects.equals(nullToEmpty(current.getDescription()), nullToEmpty(wanted.getDescription()))) {
            ObjectNode body = this.mlflow.object().put("name", name).put("description", nullToEmpty(wanted.getDescription()));
            steps = steps.then(this.mlflow.patch("registered-models/update", body).then());
        }
        steps = steps.then(syncTags(current.getLabels(), wanted.getLabels(),
                (key, value) -> this.mlflow.post("registered-models/set-tag", this.mlflow.object().put("name", name).put("key", key).put("value", value)),
                key -> this.mlflow.delete("registered-models/delete-tag", this.mlflow.object().put("name", name).put("key", key))));
        String finalName = current.getName();
        if (!Objects.equals(current.getName(), wanted.getName())) {
            ObjectNode body = this.mlflow.object().put("name", name)
                    .put("new_name", MlflowNames.registered(tenant.getId(), current.getProjectId(), wanted.getName()));
            steps = steps.then(this.mlflow.post("registered-models/rename", body).then());
            finalName = wanted.getName();
        }
        String reread = finalName;
        return steps
                .onErrorMap(MlflowClient.MlflowError.class, this::invalid)
                .then(Mono.defer(() -> findModel(tenant, current.getProjectId(), reread)));
    }

    @Override
    public Mono<Void> deleteModel(Tenant tenant, Model model) {
        ObjectNode body = this.mlflow.object().put("name", MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName()));
        return this.mlflow.delete("registered-models/delete", body).onErrorMap(MlflowClient.MlflowError.class, this::invalid).then();
    }

    // --- versions ----------------------------------------------------------------------------

    @Override
    public Flux<ModelVersion> findVersions(Tenant tenant, Model model) {
        String name = MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName());
        return aliases(tenant, model).flatMapMany(aliases ->
                pages("model-versions/search", "name = " + MlflowNames.literal(name), "model_versions", MAX_VERSIONS)
                        .filter(node -> name.equals(MlflowNames.text(node, "name")))
                        .concatMap(node -> toVersion(model, node, aliases))
                        .sort(Comparator.comparingLong((ModelVersion v) -> versionNumber(v.getId())).reversed()));
    }

    @Override
    public Mono<ModelVersion> findVersion(Tenant tenant, Model model, String version) {
        String name = MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName());
        return found(this.mlflow.get("model-versions/get", Map.of("name", name, "version", version)))
                .map(response -> response.path("model_version"))
                .flatMap(node -> toVersion(model, node, Map.of()));
    }

    @Override
    public Mono<ModelVersion> createVersion(Tenant tenant, Model model, ModelVersion version) {
        String name = MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName());
        Mono<Void> checks = this.ownership.ensureSource(tenant.getId(), model.getProjectId(), version.getSource());
        if (version.getRunId() != null && !version.getRunId().isBlank()) {
            checks = checks.then(this.ownership.ensureRun(tenant.getId(), model.getProjectId(), version.getRunId()));
        }
        ObjectNode body = this.mlflow.object().put("name", name).put("source", version.getSource());
        if (version.getRunId() != null && !version.getRunId().isBlank()) {
            body.put("run_id", version.getRunId());
        }
        if (version.getDescription() != null) {
            body.put("description", version.getDescription());
        }
        Map<String, String> tags = tagsOf(version.getMetadata());
        if (!tags.isEmpty()) {
            ArrayNode array = body.putArray("tags");
            tags.forEach((key, value) -> array.addObject().put("key", key).put("value", value));
        }
        return checks
                .then(this.mlflow.post("model-versions/create", body))
                .onErrorMap(MlflowClient.MlflowError.class, this::invalid)
                .flatMap(response -> {
                    String number = MlflowNames.text(response.path("model_version"), "version");
                    Mono<Void> stage = version.getStage() == null || version.getStage().isBlank() || "None".equalsIgnoreCase(version.getStage())
                            ? Mono.empty()
                            : transition(name, number, version.getStage());
                    return stage.then(Mono.defer(() -> findVersion(tenant, model, number)));
                });
    }

    @Override
    public Mono<ModelVersion> updateVersion(Tenant tenant, Model model, ModelVersion current, ModelVersion wanted) {
        String name = MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName());
        String number = current.getId();
        Mono<Void> steps = Mono.empty();
        if (!Objects.equals(nullToEmpty(current.getDescription()), nullToEmpty(wanted.getDescription()))) {
            steps = steps.then(this.mlflow.patch("model-versions/update", this.mlflow.object()
                    .put("name", name).put("version", number).put("description", nullToEmpty(wanted.getDescription()))).then());
        }
        if (wanted.getStage() != null && !wanted.getStage().equalsIgnoreCase(nullToEmpty(current.getStage()))) {
            steps = steps.then(transition(name, number, wanted.getStage()));
        }
        List<String> before = current.getAliases() == null ? List.of() : current.getAliases();
        List<String> after = wanted.getAliases() == null ? List.of() : wanted.getAliases();
        for (String alias : after) {
            if (!before.contains(alias)) {
                steps = steps.then(this.mlflow.post("registered-models/alias", this.mlflow.object()
                        .put("name", name).put("alias", alias).put("version", number)).then());
            }
        }
        for (String alias : before) {
            if (!after.contains(alias)) {
                steps = steps.then(this.mlflow.delete("registered-models/alias", this.mlflow.object()
                        .put("name", name).put("alias", alias)).then());
            }
        }
        steps = steps.then(syncTags(tagsOf(current.getMetadata()), tagsOf(wanted.getMetadata()),
                (key, value) -> this.mlflow.post("model-versions/set-tag", this.mlflow.object()
                        .put("name", name).put("version", number).put("key", key).put("value", value)),
                key -> this.mlflow.delete("model-versions/delete-tag", this.mlflow.object()
                        .put("name", name).put("version", number).put("key", key))));
        return steps
                .onErrorMap(MlflowClient.MlflowError.class, this::invalid)
                .then(Mono.defer(() -> findVersion(tenant, model, number)));
    }

    @Override
    public Mono<Void> deleteVersion(Tenant tenant, Model model, String version) {
        ObjectNode body = this.mlflow.object()
                .put("name", MlflowNames.registered(tenant.getId(), model.getProjectId(), model.getName()))
                .put("version", version);
        return this.mlflow.delete("model-versions/delete", body).onErrorMap(MlflowClient.MlflowError.class, this::invalid).then();
    }

    private Mono<Void> transition(String name, String version, String stage) {
        return this.mlflow.post("model-versions/transition-stage", this.mlflow.object()
                .put("name", name).put("version", version).put("stage", stage).put("archive_existing_versions", false)).then();
    }

    // --- artefacts -----------------------------------------------------------------------------

    /** Un fichier d'artefact : chemin servi, nom dans l'archive, taille. */
    record ArtifactFile(String path, String entry, long size) {
    }

    @Override
    public Mono<BlobMetadata> artifactsMetadata(Tenant tenant, Model model, ModelVersion version) {
        return files(tenant, model, version).map(files -> metadata(model, version, files));
    }

    @Override
    public Mono<Blob> downloadArtifacts(Tenant tenant, Model model, ModelVersion version) {
        return files(tenant, model, version).map(files -> {
            BlobMetadata metadata = metadata(model, version, files);
            // La taille de l'ARCHIVE n'est pas connue d'avance (compression) : pas de Content-Length.
            metadata.setSize(null);
            Flux<DataBuffer> zip = Flux.from(DataBufferUtils.outputStreamPublisher(
                    output -> writeZip(files, output), DefaultDataBufferFactory.sharedInstance,
                    task -> Schedulers.boundedElastic().schedule(task)));
            return new StreamedBlob(metadata, zip);
        });
    }

    private void writeZip(List<ArtifactFile> files, OutputStream output) {
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (ArtifactFile file : files) {
                zip.putNextEntry(new ZipEntry(file.entry()));
                // Sur boundedElastic (l'exécuteur de outputStreamPublisher) : attendre ici ne bloque
                // aucune boucle d'événements.
                DataBufferUtils.write(this.mlflow.downloadArtifact(file.path()), zip)
                        .doOnNext(DataBufferUtils::release)
                        .blockLast(Duration.ofMinutes(30));
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private BlobMetadata metadata(Model model, ModelVersion version, List<ArtifactFile> files) {
        BlobMetadata metadata = new BlobMetadata();
        metadata.setKey(model.getId() + "/" + version.getId());
        metadata.setFilename(MlflowNames.fileName(model.getName()) + "-" + version.getId() + ".zip");
        metadata.setSize(files.stream().mapToLong(ArtifactFile::size).sum());
        metadata.setContentType(MimeType.valueOf("application/zip"));
        metadata.setLastModified(version.getUpdated());
        return metadata;
    }

    /** Les fichiers de la version, bornés en nombre et en taille cumulée. */
    private Mono<List<ArtifactFile>> files(Tenant tenant, Model model, ModelVersion version) {
        return this.ownership.artifactRoot(tenant.getId(), model.getProjectId(), version.getSource())
                .flatMap(root -> {
                    List<ArtifactFile> files = new ArrayList<>();
                    return walk(root, "", files).then(Mono.fromSupplier(() -> files));
                })
                .flatMap(files -> {
                    if (files.size() > this.maxArtifactFiles) {
                        return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException(
                                "the version has more than %d artifact files".formatted(this.maxArtifactFiles)));
                    }
                    long total = files.stream().mapToLong(ArtifactFile::size).sum();
                    if (total > this.maxArtifactBytes) {
                        return Mono.error(StandardErrorCodes.MODEL_INVALID.wrapAsException(
                                "the version artifacts weigh %d bytes, more than the %d allowed".formatted(total, this.maxArtifactBytes)));
                    }
                    return Mono.just(files);
                });
    }

    private Mono<Void> walk(String root, String relative, List<ArtifactFile> files) {
        String path = relative.isEmpty() ? root : root + "/" + relative;
        return this.mlflow.listArtifacts(path)
                .onErrorMap(MlflowClient.MlflowError.class, this::invalid)
                .flatMap(listing -> {
                    JsonNode entries = listing.path("files");
                    if (!entries.isArray() || entries.isEmpty()) {
                        if (relative.isEmpty()) {
                            // La source désigne un FICHIER (pas un dossier) : l'archive le contient seul.
                            String last = root.substring(root.lastIndexOf('/') + 1);
                            files.add(new ArtifactFile(root, last, 0));
                        }
                        return Mono.<Void>empty();
                    }
                    Mono<Void> next = Mono.empty();
                    for (JsonNode entry : entries) {
                        String name = MlflowNames.text(entry, "path");
                        if (name == null || name.isBlank() || name.contains("..")) {
                            continue;
                        }
                        String child = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
                        String childRelative = relative.isEmpty() ? child : relative + "/" + child;
                        if (entry.path("is_dir").asBoolean(false)) {
                            next = next.then(Mono.defer(() -> files.size() > this.maxArtifactFiles
                                    ? Mono.empty() : walk(root, childRelative, files)));
                        } else {
                            files.add(new ArtifactFile(root + "/" + childRelative, childRelative, entry.path("file_size").asLong(0)));
                        }
                    }
                    return next;
                });
    }

    // --- correspondances -----------------------------------------------------------------------

    private java.util.Optional<Model> toModel(Tenant tenant, JsonNode node) {
        String full = MlflowNames.text(node, "name");
        String project = MlflowNames.tag(node, MlflowNames.TAG_PROJECT);
        if (full == null || project == null || !tenant.getId().equals(MlflowNames.tag(node, MlflowNames.TAG_TENANT))) {
            return java.util.Optional.empty();
        }
        String prefix = MlflowNames.registryPrefix(tenant.getId(), project);
        if (!full.startsWith(prefix) || full.length() == prefix.length()) {
            return java.util.Optional.empty();
        }
        Model model = new Model();
        model.setName(full.substring(prefix.length()));
        model.setProjectId(project);
        model.setId(MlflowNames.modelId(project, model.getName()));
        model.setDescription(blankToNull(MlflowNames.text(node, "description")));
        model.setCreated(instant(node, "creation_timestamp"));
        model.setUpdated(instant(node, "last_updated_timestamp"));
        model.setLabels(MlflowNames.userTags(node));
        Metadata metadata = new Metadata();
        Map<String, Object> aliases = new LinkedHashMap<>();
        JsonNode array = node.get("aliases");
        if (array != null && array.isArray()) {
            for (JsonNode alias : array) {
                aliases.put(MlflowNames.text(alias, "alias"), MlflowNames.text(alias, "version"));
            }
        }
        if (!aliases.isEmpty()) {
            metadata.set("aliases", aliases);
        }
        model.setMetadata(metadata);
        return java.util.Optional.of(model);
    }

    /** Alias du modèle, par version : MLflow ne les rend pas dans la recherche des versions. */
    private Mono<Map<String, List<String>>> aliases(Tenant tenant, Model model) {
        return registeredModel(tenant, model.getProjectId(), model.getName())
                .map(node -> {
                    Map<String, List<String>> byVersion = new HashMap<>();
                    JsonNode array = node.get("aliases");
                    if (array != null && array.isArray()) {
                        for (JsonNode alias : array) {
                            byVersion.computeIfAbsent(MlflowNames.text(alias, "version"), k -> new ArrayList<>())
                                    .add(MlflowNames.text(alias, "alias"));
                        }
                    }
                    return byVersion;
                })
                .defaultIfEmpty(Map.of());
    }

    private Mono<ModelVersion> toVersion(Model model, JsonNode node, Map<String, List<String>> aliasesByVersion) {
        ModelVersion version = new ModelVersion();
        String number = MlflowNames.text(node, "version");
        version.setId(number);
        version.setName(number);
        version.setModelId(model.getId());
        version.setProjectId(model.getProjectId());
        version.setDescription(blankToNull(MlflowNames.text(node, "description")));
        version.setCreated(instant(node, "creation_timestamp"));
        version.setUpdated(instant(node, "last_updated_timestamp"));
        version.setSource(MlflowNames.text(node, "source"));
        version.setRunId(blankToNull(MlflowNames.text(node, "run_id")));
        version.setStage(MlflowNames.text(node, "current_stage"));
        version.setStatus(MlflowNames.text(node, "status"));
        List<String> aliases = new ArrayList<>();
        JsonNode array = node.get("aliases");
        if (array != null && array.isArray()) {
            array.forEach(alias -> aliases.add(alias.asString()));
        } else if (aliasesByVersion.containsKey(number)) {
            aliases.addAll(aliasesByVersion.get(number));
        }
        version.setAliases(aliases);
        Map<String, String> tags = MlflowNames.userTags(node);
        Mono<String> experiment = version.getRunId() == null ? Mono.empty()
                : this.ownership.experimentOfRun(version.getRunId()).onErrorResume(e -> Mono.empty());
        return experiment.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()).map(experimentId -> {
            experimentId.ifPresent(version::setExperimentId);
            // Convention de la console (model-stage.ts) : étape, run et source aussi dans `metadata`.
            Metadata metadata = new Metadata();
            metadata.set("stage", version.getStage());
            metadata.set("source", version.getSource());
            metadata.set("project_id", version.getProjectId());
            if (version.getRunId() != null) {
                metadata.set("run_id", version.getRunId());
            }
            experimentId.ifPresent(id -> metadata.set("experiment_id", id));
            if (!tags.isEmpty()) {
                metadata.set("tags", new LinkedHashMap<String, Object>(tags));
            }
            version.setMetadata(metadata);
            return version;
        });
    }

    /** {@code metadata.tags} d'une version (convention de la console), clés réservées écartées. */
    static Map<String, String> tagsOf(Metadata metadata) {
        Map<String, String> tags = new LinkedHashMap<>();
        Object raw = metadata == null ? null : metadata.any().get("tags");
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (key != null && value != null && !String.valueOf(key).startsWith(MlflowNames.RESERVED_TAG_PREFIX)) {
                    tags.put(String.valueOf(key), String.valueOf(value));
                }
            });
        }
        return tags;
    }

    private static Mono<Void> syncTags(Map<String, String> before, Map<String, String> after,
                                       java.util.function.BiFunction<String, String, Mono<JsonNode>> set,
                                       Function<String, Mono<JsonNode>> remove) {
        Map<String, String> old = before == null ? Map.of() : before;
        Map<String, String> wanted = after == null ? Map.of() : after;
        Mono<Void> steps = Mono.empty();
        for (Map.Entry<String, String> entry : wanted.entrySet()) {
            if (entry.getKey().startsWith(MlflowNames.RESERVED_TAG_PREFIX)) {
                continue;
            }
            if (!Objects.equals(old.get(entry.getKey()), entry.getValue())) {
                steps = steps.then(set.apply(entry.getKey(), entry.getValue()).then());
            }
        }
        for (String key : old.keySet()) {
            if (!wanted.containsKey(key) && !key.startsWith(MlflowNames.RESERVED_TAG_PREFIX)) {
                steps = steps.then(remove.apply(key).then());
            }
        }
        return steps;
    }

    /** Toutes les pages d'une recherche MLflow (jeton de page), bornées à {@code max} éléments. */
    private Flux<JsonNode> pages(String operation, String filter, String field, int max) {
        return page(operation, filter, field, null, 0, max);
    }

    private Flux<JsonNode> page(String operation, String filter, String field, String token, int seen, int max) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("filter", filter);
        query.put("max_results", String.valueOf(PAGE));
        if (token != null) {
            query.put("page_token", token);
        }
        return this.mlflow.get(operation, query)
                .flatMapMany(response -> {
                    List<JsonNode> items = new ArrayList<>();
                    JsonNode array = response.get(field);
                    if (array != null && array.isArray()) {
                        array.forEach(items::add);
                    }
                    String next = MlflowNames.text(response, "next_page_token");
                    int total = seen + items.size();
                    Flux<JsonNode> current = Flux.fromIterable(items);
                    if (next == null || next.isBlank() || items.isEmpty() || total >= max) {
                        return current;
                    }
                    return current.concatWith(page(operation, filter, field, next, total, max));
                });
    }

    private static <T> Mono<T> found(Mono<T> call) {
        return call.onErrorResume(MlflowClient.MlflowError.class, e -> e.notFound() ? Mono.empty() : Mono.error(e));
    }

    private InternalException invalid(MlflowClient.MlflowError e) {
        if (e.notFound()) {
            return StandardErrorCodes.MODEL_INVALID.wrapAsException("not found: " + e.getMessage());
        }
        return StandardErrorCodes.MODEL_INVALID.wrapAsException(e.getMessage());
    }

    private static Instant instant(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : Instant.ofEpochMilli(value.asLong());
    }

    private static long versionNumber(String id) {
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** Un blob produit en flux : seul {@link #toDataBuffer()} sert (le téléchargement). */
    record StreamedBlob(BlobMetadata metadata, Flux<DataBuffer> data) implements Blob {
        @Override
        public BlobMetadata getMetadata() {
            return this.metadata;
        }

        @Override
        public Mono<byte[]> toBytes() {
            return DataBufferUtils.join(this.data).map(buffer -> {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                DataBufferUtils.release(buffer);
                return bytes;
            });
        }

        @Override
        public Flux<DataBuffer> toDataBuffer() {
            return this.data;
        }

        @Override
        public Mono<InputStream> toInputStream() {
            return toBytes().map(java.io.ByteArrayInputStream::new);
        }
    }
}
