package graal.systems.system.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.ReadableRows;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Experiment;
import graal.systems.system.ExperimentRun;
import graal.systems.system.Project;
import graal.systems.system.RunMetric;
import graal.systems.system.RunParam;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ExperimentRepositoryAdapter;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The experiments of {@code /api/v1/projects/{p}/experiments} on the MLflow tracking server (F7.1,
 * ADR 0042 §2), with the proxy's conventions: an experiment is the MLflow experiment
 * {@code <tenant>/<project>/<name>} carrying the tags {@value MlflowNames#TAG_TENANT} and
 * {@value MlflowNames#TAG_PROJECT}, an experiment run is the MLflow run. What the {@code mlflow}
 * client of a run writes through the proxy is therefore read in the API and in the console, and vice versa.
 *
 * <p>Chosen instead of the PostgreSQL store ({@code R2dbcExperimentRepositoryAdapterImpl}) as soon as a
 * server is configured ({@code graal.mlflow.url}). PERMISSIONS, quotas, activities and assignments
 * remain those of {@code ExperimentManager}, which sees no difference: only the store changes.</p>
 *
 * <ul>
 *   <li>description = tag {@code mlflow.note.content} (the one MLflow displays); tags = tags
 *       other than {@code graal.*} and {@code mlflow.*}; owner = tag {@code graal.owner};</li>
 *   <li>a run created by a graal run (run token, proxy) carries {@code graal.job_id} and
 *       {@code graal.job_run_id}: the API returns them in {@code job_id} / {@code job_run_id};</li>
 *   <li>a deleted experiment ({@code lifecycle_stage = deleted}) is absent.</li>
 * </ul>
 */
public class MlflowExperimentRepositoryAdapter implements ExperimentRepositoryAdapter {

    static final String TAG_NOTE = "mlflow.note.content";
    static final String TAG_OWNER = "graal.owner";
    static final String TAG_JOB = "graal.job_id";
    static final String TAG_JOB_RUN = "graal.job_run_id";
    static final int PAGE = 1_000;
    static final int MAX = 10_000;

    private final MlflowClient mlflow;

    public MlflowExperimentRepositoryAdapter(MlflowClient mlflow) {
        this.mlflow = mlflow;
    }

    // --- experiments -----------------------------------------------------------------------------

    @Override
    public Mono<Page<Experiment>> findExperiments(Tenant tenant, Project project, Pageable pageable, Optional<String> name,
                                                  ReadableRows readable) {
        if (readable.isEmpty()) {
            return Mono.just(new PageImpl<>(List.of(), pageable, 0));
        }
        String wanted = name.map(n -> n.trim().toLowerCase(Locale.ROOT)).filter(n -> !n.isEmpty()).orElse(null);
        return searchExperiments(scope(tenant.getId(), project.getId()))
                .concatMap(node -> Mono.justOrEmpty(toExperiment(tenant.getId(), node)))
                .filter(e -> project.getId().equals(e.getProjectId()))
                .filter(e -> wanted == null || e.getName().toLowerCase(Locale.ROOT).contains(wanted))
                .filter(e -> readable.covers(e.getId(), e.getProjectId()))
                .sort(Comparator.comparing(Experiment::getCreated, Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
                        .thenComparing(Experiment::getId))
                .collectList()
                .map(all -> page(all, pageable));
    }

    @Override
    public Flux<Experiment> findAllExperiments(Tenant tenant) {
        return searchExperiments(MlflowNames.tagEquals(MlflowNames.TAG_TENANT, tenant.getId()))
                .concatMap(node -> Mono.justOrEmpty(toExperiment(tenant.getId(), node)));
    }

    @Override
    public Mono<Experiment> findExperimentById(Tenant tenant, Project project, String id) {
        return findExperimentById(tenant, id).filter(e -> project.getId().equals(e.getProjectId()));
    }

    @Override
    public Mono<Experiment> findExperimentById(Tenant tenant, String id) {
        if (id == null || id.isBlank()) {
            return Mono.empty();
        }
        return found(this.mlflow.get("experiments/get", Map.of("experiment_id", id)))
                .flatMap(response -> Mono.justOrEmpty(toExperiment(tenant.getId(), response.path("experiment"))));
    }

    @Override
    public Mono<Experiment> createExperiment(Tenant tenant, Project project, Experiment experiment) {
        ObjectNode body = this.mlflow.object().put("name", MlflowNames.experimentPrefix(tenant.getId(), project.getId()) + experiment.getName());
        ArrayNode tags = body.putArray("tags");
        userTags(experiment.getLabels()).forEach((k, v) -> tags.addObject().put("key", k).put("value", v));
        if (experiment.getDescription() != null && !experiment.getDescription().isBlank()) {
            tags.addObject().put("key", TAG_NOTE).put("value", experiment.getDescription());
        }
        if (experiment.getOwner() != null) {
            tags.addObject().put("key", TAG_OWNER).put("value", experiment.getOwner());
        }
        tags.addObject().put("key", MlflowNames.TAG_TENANT).put("value", tenant.getId());
        tags.addObject().put("key", MlflowNames.TAG_PROJECT).put("value", project.getId());
        return this.mlflow.post("experiments/create", body)
                .onErrorMap(MlflowClient.MlflowError.class, e -> e.alreadyExists()
                        ? StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException("an experiment named '%s' already exists in this project".formatted(experiment.getName()))
                        : StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage()))
                .flatMap(response -> findExperimentById(tenant, project, MlflowNames.text(response, "experiment_id")));
    }

    @Override
    public Mono<Experiment> updateExperiment(Tenant tenant, Project project, Experiment experiment) {
        return findExperimentById(tenant, project, experiment.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.EXPERIMENT_NOT_FOUND.wrapAsException(experiment.getId())))
                .flatMap(current -> {
                    String id = current.getId();
                    Mono<Void> steps = Mono.empty();
                    if (!Objects.equals(current.getName(), experiment.getName()) && experiment.getName() != null && !experiment.getName().isBlank()) {
                        steps = steps.then(this.mlflow.post("experiments/update", this.mlflow.object().put("experiment_id", id)
                                .put("new_name", MlflowNames.experimentPrefix(tenant.getId(), project.getId()) + experiment.getName())).then());
                    }
                    if (!Objects.equals(blank(current.getDescription()), blank(experiment.getDescription()))) {
                        steps = steps.then(experimentTag(id, TAG_NOTE, blank(experiment.getDescription())));
                    }
                    Map<String, String> before = userTags(current.getLabels());
                    Map<String, String> after = userTags(experiment.getLabels());
                    for (Map.Entry<String, String> label : after.entrySet()) {
                        if (!Objects.equals(before.get(label.getKey()), label.getValue())) {
                            steps = steps.then(experimentTag(id, label.getKey(), label.getValue()));
                        }
                    }
                    for (String key : before.keySet()) {
                        if (!after.containsKey(key)) {
                            steps = steps.then(this.mlflow.post("experiments/delete-experiment-tag",
                                    this.mlflow.object().put("experiment_id", id).put("key", key)).then());
                        }
                    }
                    return steps.onErrorMap(MlflowClient.MlflowError.class, e -> StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage()))
                            .then(Mono.defer(() -> findExperimentById(tenant, project, id)));
                });
    }

    @Override
    public Mono<Void> deleteExperiment(Tenant tenant, Project project, Experiment experiment) {
        return this.mlflow.post("experiments/delete", this.mlflow.object().put("experiment_id", experiment.getId()))
                .onErrorResume(MlflowClient.MlflowError.class, e -> e.notFound()
                        ? Mono.error(StandardErrorCodes.EXPERIMENT_NOT_FOUND.wrapAsException(experiment.getId()))
                        : Mono.error(StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage())))
                .then();
    }

    // --- runs --------------------------------------------------------------------------------------

    @Override
    public Mono<ExperimentRun> findExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id) {
        return run(id).filter(node -> experiment.getId().equals(MlflowNames.text(node.path("info"), "experiment_id")))
                .map(node -> toRun(project.getId(), node));
    }

    @Override
    public Mono<Void> deleteExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id) {
        return this.mlflow.post("runs/delete", this.mlflow.object().put("run_id", id))
                .onErrorResume(MlflowClient.MlflowError.class, e -> e.notFound()
                        ? Mono.error(StandardErrorCodes.EXPERIMENT_NOT_FOUND.wrapAsException(id))
                        : Mono.error(StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage())))
                .then();
    }

    @Override
    public Mono<ExperimentRun> createRunForExperiment(Tenant tenant, Project project, Experiment experiment, ExperimentRun run) {
        ObjectNode body = this.mlflow.object().put("experiment_id", experiment.getId())
                .put("start_time", (run.getStart() == null ? Instant.now() : run.getStart()).toEpochMilli());
        if (run.getName() != null && !run.getName().isBlank()) {
            body.put("run_name", run.getName());
        }
        ArrayNode tags = body.putArray("tags");
        userTags(run.getLabels()).forEach((k, v) -> tags.addObject().put("key", k).put("value", v));
        if (run.getDescription() != null && !run.getDescription().isBlank()) {
            tags.addObject().put("key", TAG_NOTE).put("value", run.getDescription());
        }
        return this.mlflow.post("runs/create", body)
                .onErrorMap(MlflowClient.MlflowError.class, e -> StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage()))
                .map(response -> toRun(project.getId(), response.path("run")));
    }

    @Override
    public Mono<ExperimentRun> updateExperimentRun(Tenant tenant, Project project, ExperimentRun run) {
        return run(run.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.EXPERIMENT_NOT_FOUND.wrapAsException(run.getId())))
                .flatMap(node -> {
                    ExperimentRun current = toRun(project.getId(), node);
                    ObjectNode update = this.mlflow.object().put("run_id", run.getId());
                    boolean changed = false;
                    if (run.getStatus() != null && !run.getStatus().equalsIgnoreCase(String.valueOf(current.getStatus()))) {
                        String status = status(run.getStatus());
                        if (status == null) {
                            return Mono.error(StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(
                                    "unknown run status '%s' (RUNNING, SCHEDULED, FINISHED, FAILED, KILLED)".formatted(run.getStatus())));
                        }
                        update.put("status", status);
                        changed = true;
                    }
                    if (run.getEnd() != null && !run.getEnd().equals(current.getEnd())) {
                        update.put("end_time", run.getEnd().toEpochMilli());
                        changed = true;
                    }
                    if (run.getName() != null && !run.getName().equals(current.getName())) {
                        update.put("run_name", run.getName());
                        changed = true;
                    }
                    Mono<Void> steps = changed ? this.mlflow.post("runs/update", update).then() : Mono.empty();
                    if (!Objects.equals(blank(current.getDescription()), blank(run.getDescription()))) {
                        steps = steps.then(runTag(run.getId(), TAG_NOTE, blank(run.getDescription())));
                    }
                    Map<String, String> before = userTags(current.getLabels());
                    Map<String, String> after = userTags(run.getLabels());
                    for (Map.Entry<String, String> label : after.entrySet()) {
                        if (!Objects.equals(before.get(label.getKey()), label.getValue())) {
                            steps = steps.then(runTag(run.getId(), label.getKey(), label.getValue()));
                        }
                    }
                    for (String key : before.keySet()) {
                        if (!after.containsKey(key)) {
                            steps = steps.then(this.mlflow.post("runs/delete-tag", this.mlflow.object().put("run_id", run.getId()).put("key", key)).then());
                        }
                    }
                    return steps.onErrorMap(MlflowClient.MlflowError.class, e -> StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage()))
                            .then(Mono.defer(() -> run(run.getId()).map(n -> toRun(project.getId(), n))));
                });
    }

    @Override
    public Mono<Experiment> findExperimentByRunId(Tenant tenant, Project project, String runId) {
        return run(runId).flatMap(node -> findExperimentById(tenant, project, MlflowNames.text(node.path("info"), "experiment_id")));
    }

    @Override
    public Mono<Page<ExperimentRun>> findRunsForExperiment(Tenant tenant, Project project, Experiment experiment, Pageable pageable) {
        return searchRuns(experiment.getId())
                .map(node -> toRun(project.getId(), node))
                .sort(Comparator.comparing(ExperimentRun::getStart, Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
                        .thenComparing(ExperimentRun::getId))
                .collectList()
                .map(all -> page(all, pageable));
    }

    // --- metrics and parameters ----------------------------------------------------------------

    @Override
    public Mono<RunMetric> logRunMetric(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunMetric runMetric) {
        if (runMetric.getKey() == null || runMetric.getKey().isBlank() || runMetric.getValue() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException(runMetric.getKey() == null || runMetric.getKey().isBlank() ? "key" : "value"));
        }
        long timestamp = runMetric.getTimestamp() == null ? Instant.now().toEpochMilli() : runMetric.getTimestamp();
        ObjectNode body = this.mlflow.object().put("run_id", run.getId()).put("key", runMetric.getKey())
                .put("value", runMetric.getValue()).put("timestamp", timestamp).put("step", runMetric.getStep());
        return this.mlflow.post("runs/log-metric", body)
                .onErrorMap(MlflowClient.MlflowError.class, e -> StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage()))
                .then(Mono.fromSupplier(() -> {
                    runMetric.setRunId(run.getId());
                    runMetric.setTimestamp(timestamp);
                    return runMetric;
                }));
    }

    @Override
    public Flux<RunMetric> getRunMetrics(Tenant tenant, Project project, Experiment exp, ExperimentRun run) {
        return run(run.getId()).flatMapMany(node -> {
            List<String> keys = new ArrayList<>();
            node.path("data").path("metrics").forEach(metric -> {
                String key = MlflowNames.text(metric, "key");
                if (key != null && !keys.contains(key)) {
                    keys.add(key);
                }
            });
            return Flux.fromIterable(keys).concatMap(key ->
                    this.mlflow.get("metrics/get-history", Map.of("run_id", run.getId(), "metric_key", key, "max_results", "25000"))
                            .flatMapMany(history -> Flux.fromIterable(list(history.path("metrics"))))
                            .map(metric -> toMetric(run.getId(), metric)));
        });
    }

    @Override
    public Flux<RunMetric> getExperimentMetrics(Tenant tenant, Project project, Experiment exp) {
        // The latest value of each metric, per run (what the run comparison shows).
        return searchRuns(exp.getId()).concatMap(node -> {
            String runId = MlflowNames.text(node.path("info"), "run_id");
            return Flux.fromIterable(list(node.path("data").path("metrics"))).map(metric -> toMetric(runId, metric));
        });
    }

    @Override
    public Mono<RunParam> logRunParam(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunParam runParam) {
        if (runParam.getKey() == null || runParam.getKey().isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("key"));
        }
        ObjectNode body = this.mlflow.object().put("run_id", run.getId()).put("key", runParam.getKey())
                .put("value", runParam.getValue() == null ? "" : runParam.getValue());
        return this.mlflow.post("runs/log-parameter", body)
                .onErrorMap(MlflowClient.MlflowError.class, e -> StandardErrorCodes.EXPERIMENT_INVALID.wrapAsException(e.getMessage()))
                .then(Mono.fromSupplier(() -> {
                    runParam.setRunId(run.getId());
                    return runParam;
                }));
    }

    @Override
    public Flux<RunParam> getRunParams(Tenant tenant, Project project, Experiment exp, ExperimentRun run) {
        return run(run.getId()).flatMapMany(node -> Flux.fromIterable(list(node.path("data").path("params"))))
                .map(param -> {
                    RunParam value = new RunParam();
                    value.setRunId(run.getId());
                    value.setKey(MlflowNames.text(param, "key"));
                    value.setValue(MlflowNames.text(param, "value"));
                    return value;
                });
    }

    // --- matches -----------------------------------------------------------------------

    private Optional<Experiment> toExperiment(String tenant, JsonNode node) {
        if (node == null || node.isMissingNode() || !tenant.equals(MlflowNames.tag(node, MlflowNames.TAG_TENANT))
                || "deleted".equals(MlflowNames.text(node, "lifecycle_stage"))) {
            return Optional.empty();
        }
        String project = MlflowNames.tag(node, MlflowNames.TAG_PROJECT);
        String full = MlflowNames.text(node, "name");
        String prefix = project == null ? null : MlflowNames.experimentPrefix(tenant, project);
        if (prefix == null || full == null || !full.startsWith(prefix)) {
            return Optional.empty();
        }
        Experiment experiment = new Experiment();
        experiment.setId(MlflowNames.text(node, "experiment_id"));
        experiment.setName(full.substring(prefix.length()));
        experiment.setProjectId(project);
        experiment.setDescription(MlflowNames.tag(node, TAG_NOTE));
        experiment.setOwner(MlflowNames.tag(node, TAG_OWNER));
        experiment.setCreated(instant(node, "creation_time"));
        experiment.setUpdated(instant(node, "last_update_time"));
        experiment.setLabels(new java.util.HashMap<>(MlflowNames.userTags(node)));
        Metadata metadata = new Metadata();
        metadata.set("artifact_location", MlflowNames.text(node, "artifact_location"));
        experiment.setMetadata(metadata);
        return Optional.of(experiment);
    }

    private ExperimentRun toRun(String projectId, JsonNode node) {
        JsonNode info = node.path("info");
        JsonNode tags = node.path("data");
        ExperimentRun run = new ExperimentRun();
        run.setId(MlflowNames.text(info, "run_id"));
        run.setExperimentId(MlflowNames.text(info, "experiment_id"));
        run.setProjectId(projectId);
        run.setName(MlflowNames.text(info, "run_name"));
        run.setStatus(MlflowNames.text(info, "status"));
        run.setStart(instant(info, "start_time"));
        run.setEnd(instant(info, "end_time"));
        run.setUpdate(run.getEnd() != null ? run.getEnd() : run.getStart());
        run.setArtifactUri(MlflowNames.text(info, "artifact_uri"));
        run.setDescription(MlflowNames.tag(tags, TAG_NOTE));
        run.setLabels(new java.util.HashMap<>(MlflowNames.userTags(tags)));
        run.setJobId(MlflowNames.tag(tags, TAG_JOB));
        run.setJobRunId(MlflowNames.tag(tags, TAG_JOB_RUN));
        Metadata metadata = new Metadata();
        Map<String, Object> params = new LinkedHashMap<>();
        list(tags.path("params")).forEach(p -> params.put(MlflowNames.text(p, "key"), MlflowNames.text(p, "value")));
        Map<String, Object> metrics = new LinkedHashMap<>();
        list(tags.path("metrics")).forEach(m -> metrics.put(MlflowNames.text(m, "key"), m.path("value").asDouble()));
        if (!params.isEmpty()) {
            metadata.set("params", params);
        }
        if (!metrics.isEmpty()) {
            metadata.set("metrics", metrics);
        }
        run.setMetadata(metadata);
        return run;
    }

    private static RunMetric toMetric(String runId, JsonNode metric) {
        RunMetric value = new RunMetric();
        value.setRunId(runId);
        value.setKey(MlflowNames.text(metric, "key"));
        value.setValue(metric.path("value").asDouble());
        value.setStep(metric.path("step").asLong(0));
        value.setTimestamp(metric.path("timestamp").asLong(0));
        return value;
    }

    // --- MLflow --------------------------------------------------------------------------------

    private static String scope(String tenant, String project) {
        return MlflowNames.tagEquals(MlflowNames.TAG_TENANT, tenant) + " AND " + MlflowNames.tagEquals(MlflowNames.TAG_PROJECT, project);
    }

    private Flux<JsonNode> searchExperiments(String filter) {
        return pages("experiments/search", filter, null, "experiments", null, 0);
    }

    private Flux<JsonNode> searchRuns(String experimentId) {
        return pages("runs/search", null, experimentId, "runs", null, 0);
    }

    private Flux<JsonNode> pages(String operation, String filter, String experimentId, String field, String token, int seen) {
        ObjectNode body = this.mlflow.object().put("max_results", PAGE);
        if (filter != null) {
            body.put("filter", filter);
        }
        if (experimentId != null) {
            body.putArray("experiment_ids").add(experimentId);
            body.putArray("order_by").add("attributes.start_time DESC");
        }
        if (token != null) {
            body.put("page_token", token);
        }
        return this.mlflow.post(operation, body).flatMapMany(response -> {
            List<JsonNode> items = list(response.path(field));
            String next = MlflowNames.text(response, "next_page_token");
            Flux<JsonNode> current = Flux.fromIterable(items);
            int total = seen + items.size();
            if (next == null || next.isBlank() || items.isEmpty() || total >= MAX) {
                return current;
            }
            return current.concatWith(pages(operation, filter, experimentId, field, next, total));
        });
    }

    private Mono<JsonNode> run(String runId) {
        if (runId == null || runId.isBlank()) {
            return Mono.empty();
        }
        return found(this.mlflow.get("runs/get", Map.of("run_id", runId))).map(response -> response.path("run"));
    }

    private Mono<Void> experimentTag(String id, String key, String value) {
        return this.mlflow.post("experiments/set-experiment-tag", this.mlflow.object().put("experiment_id", id).put("key", key).put("value", value)).then();
    }

    private Mono<Void> runTag(String id, String key, String value) {
        return this.mlflow.post("runs/set-tag", this.mlflow.object().put("run_id", id).put("key", key).put("value", value)).then();
    }

    private static Map<String, String> userTags(Map<String, String> labels) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (labels != null) {
            labels.forEach((k, v) -> {
                if (k != null && v != null && !k.startsWith(MlflowNames.RESERVED_TAG_PREFIX) && !k.startsWith("mlflow.")) {
                    tags.put(k, v);
                }
            });
        }
        return tags;
    }

    private static String status(String value) {
        for (String status : new String[]{"RUNNING", "SCHEDULED", "FINISHED", "FAILED", "KILLED"}) {
            if (status.equalsIgnoreCase(value.trim())) {
                return status;
            }
        }
        // The graal vocabulary (job runs): complete → FINISHED.
        if ("complete".equalsIgnoreCase(value.trim()) || "completed".equalsIgnoreCase(value.trim())) {
            return "FINISHED";
        }
        return null;
    }

    private static <T> Page<T> page(List<T> all, Pageable pageable) {
        if (pageable.isUnpaged()) {
            return new PageImpl<>(all, pageable, all.size());
        }
        int from = (int) Math.min(pageable.getOffset(), all.size());
        int to = Math.min(from + pageable.getPageSize(), all.size());
        return new PageImpl<>(all.subList(from, to), pageable, all.size());
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> items = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(items::add);
        }
        return items;
    }

    private static <T> Mono<T> found(Mono<T> call) {
        return call.onErrorResume(MlflowClient.MlflowError.class, e -> e.notFound() || e.status() == 400 && "INVALID_PARAMETER_VALUE".equals(e.code())
                ? Mono.empty() : Mono.error(e));
    }

    private static Instant instant(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() || value.asLong(0) == 0 ? null : Instant.ofEpochMilli(value.asLong());
    }

    private static String blank(String value) {
        return value == null ? "" : value;
    }
}
