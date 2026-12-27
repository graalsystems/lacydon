package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.LowCodePreview;
import graal.systems.system.LowCodePreviewRequest;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.LowCodePreviewRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LowCodePreviewManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The preview of a low-code step (F2.4, lot L07, ADR 0072): an EPHEMERAL run, not a permanent
 * Zeppelin ({@code v1-scope.md} §7, reason for the 501s of {@code /sessions}).
 *
 * <ol>
 *   <li>The job's DAG is reduced to the targeted step and its ANCESTORS (a write that does not lead there
 *       is not run), then receives a {@code preview} task that prints at most {@code limit}
 *       rows ({@code GRAAL_PREVIEW}).</li>
 *   <li>The run goes through the ordinary path ({@link JobManagerInputPort#createPreviewRun}: permission
 *       {@code /run/create}, quotas, project secrets, egress, frozen definition), in pandas mode
 *       (pyspark if the job is pyspark) — the stored job does not change.</li>
 *   <li>At the end of the run, the line is read back ({@code RunArtifacts}) and stored here;
 *       {@code GET …/previews/{id}} returns it.</li>
 * </ol>
 * <p>A write step is previewed through what it would write: its dependency.</p>
 */
@Slf4j
@Service
public class LowCodePreviewManager implements LowCodePreviewManagerInputPort {

    static final String PREVIEW_TASK = "graal_preview";
    static final String RUN_MARKER = "lowcode_preview";
    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 500;
    private static final Pattern TASK_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$");

    private final LowCodePreviewRepositoryAdapter repository;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final InstantFactory instantFactory;

    public LowCodePreviewManager(LowCodePreviewRepositoryAdapter repository, ObjectProvider<JobManagerInputPort> jobs, InstantFactory instantFactory) {
        this.repository = repository;
        this.jobs = jobs;
        this.instantFactory = instantFactory;
    }

    @Override
    public Mono<LowCodePreview> createPreview(Tenant tenant, String jobId, Mono<LowCodePreviewRequest> body) {
        JobManagerInputPort jobManager = this.jobs.getObject();
        // The job is READ first (read permission, otherwise refusal / 404); the launch checks /run/create again.
        return jobManager.findJobByJobId(tenant, jobId).flatMap(job -> {
            if (!(job.getOptions() instanceof LowCodeOptions lowCode) || lowCode.getDefinition() == null) {
                return Mono.error(StandardErrorCodes.PREVIEW_INVALID.wrapAsException("only a low-code job with a definition can be previewed"));
            }
            return body.switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("task")))
                    .flatMap(request -> {
                        if (request.getTask() == null || !TASK_ID.matcher(request.getTask()).matches()) {
                            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("task"));
                        }
                        int limit = request.getLimit() == null ? DEFAULT_LIMIT : request.getLimit();
                        if (limit < 1 || limit > MAX_LIMIT) {
                            return Mono.error(StandardErrorCodes.PREVIEW_INVALID.wrapAsException("limit must be between 1 and " + MAX_LIMIT));
                        }
                        JsonNode definition = previewDefinition(lowCode.getDefinition(), request.getTask(), limit);
                        String mode = "pyspark".equalsIgnoreCase(lowCode.getMode()) ? "pyspark" : "pandas";
                        return infrastructure(jobManager, tenant, jobId, request.getInfrastructureId())
                                .flatMap(infrastructureId -> currentUser().defaultIfEmpty("").flatMap(user -> {
                                    LowCodePreview preview = new LowCodePreview();
                                    preview.setId(UUID.randomUUID().toString());
                                    preview.setJobId(job.getId());
                                    preview.setProjectId(job.getProjectId());
                                    preview.setTaskId(request.getTask());
                                    preview.setStatus("pending");
                                    preview.setOwner(user.isEmpty() ? null : user);
                                    preview.setCreated(this.instantFactory.now());
                                    preview.setUpdated(preview.getCreated());
                                    JobRun run = new JobRun();
                                    run.setInfrastructureId(infrastructureId);
                                    run.setName("Preview " + request.getTask());
                                    run.setDescription("Preview of step " + request.getTask() + " (" + limit + " rows)");
                                    Metadata metadata = new Metadata();
                                    metadata.set(RUN_MARKER, preview.getId());
                                    run.setMetadata(metadata);
                                    return this.repository.create(tenant, preview)
                                            .then(jobManager.createPreviewRun(tenant, jobId, run, definition, mode))
                                            .flatMap(started -> {
                                                preview.setRunId(started.getId());
                                                preview.setStatus("running");
                                                preview.setUpdated(this.instantFactory.now());
                                                return this.repository.update(tenant, preview);
                                            })
                                            .onErrorResume(e -> {
                                                // The launch refused (permission, quota, secret, validation): the preview says so
                                                // AND the caller receives the explicit error.
                                                preview.setStatus("failed");
                                                preview.setError(LaunchFailures.message(e));
                                                log.warn("preview {} of job {} not launched", preview.getId(), jobId, e);
                                                preview.setUpdated(this.instantFactory.now());
                                                return this.repository.update(tenant, preview).then(Mono.error(e));
                                            });
                                }));
                    });
        });
    }

    /** The requested infrastructure, otherwise that of the job's last run, otherwise explicit 400. */
    private static Mono<String> infrastructure(JobManagerInputPort jobs, Tenant tenant, String jobId, String requested) {
        if (requested != null && !requested.isBlank()) {
            return Mono.just(requested);
        }
        return jobs.findRunsByJobId(tenant, jobId)
                .filter(r -> r.getInfrastructureId() != null && r.getCreated() != null)
                .sort((a, b) -> b.getCreated().compareTo(a.getCreated()))
                .next()
                .map(JobRun::getInfrastructureId)
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id")));
    }

    /**
     * The preview DAG: the targeted step and its ancestors, in the original order, then the
     * {@code preview} task. The write step is previewed through its dependency. Unknown step: 400.
     */
    static JsonNode previewDefinition(JsonNode definition, String task, int limit) {
        JsonNode tasks = definition.path("tasks");
        if (!tasks.isArray()) {
            throw StandardErrorCodes.PREVIEW_INVALID.wrapAsException("the definition has no tasks");
        }
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        tasks.forEach(t -> byId.put(t.path("id").asString(""), t));
        JsonNode target = byId.get(task);
        if (target == null) {
            throw StandardErrorCodes.PREVIEW_INVALID.wrapAsException("no task " + task + " in the definition");
        }
        String previewed = task;
        if ("write".equals(target.path("type").asString("")) && target.path("dependency").isArray() && !target.path("dependency").isEmpty()) {
            previewed = target.path("dependency").get(0).asString();
        }
        Set<String> keep = new LinkedHashSet<>();
        Deque<String> todo = new ArrayDeque<>();
        todo.add(previewed);
        while (!todo.isEmpty()) {
            String id = todo.pop();
            if (!keep.add(id)) {
                continue;
            }
            JsonNode t = byId.get(id);
            if (t != null && t.path("dependency").isArray()) {
                t.path("dependency").forEach(d -> todo.add(d.asString()));
            }
        }
        ObjectNode result = ((ObjectNode) definition).deepCopy();
        ArrayNode kept = JsonNodeFactory.instance.arrayNode();
        tasks.forEach(t -> {
            if (keep.contains(t.path("id").asString(""))) {
                kept.add(t.deepCopy());
            }
        });
        ObjectNode preview = JsonNodeFactory.instance.objectNode();
        preview.put("id", PREVIEW_TASK);
        preview.put("type", "preview");
        preview.putArray("dependency").add(previewed);
        preview.putObject("params").put("limit", limit);
        kept.add(preview);
        result.set("tasks", kept);
        return result;
    }

    @Override
    public Mono<LowCodePreview> findPreview(Tenant tenant, String jobId, String previewId) {
        return this.jobs.getObject().findJobByJobId(tenant, jobId)
                .flatMap(job -> this.repository.findById(tenant, job.getId(), previewId));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Mono<Void> completePreview(Tenant tenant, JobRun run, String eventType, Map<String, Object> artifact) {
        Object marker = run.getMetadata() == null ? null : run.getMetadata().any().get(RUN_MARKER);
        if (!(marker instanceof String)) {
            return Mono.empty();
        }
        return this.repository.findByRunId(tenant, run.getId())
                .flatMap(preview -> {
                    if (artifact != null) {
                        preview.setStatus("complete");
                        preview.setResult(artifact);
                    } else {
                        preview.setStatus("failed");
                        preview.setError("complete".equalsIgnoreCase(eventType)
                                ? "the run ended without printing a preview" : "the preview run failed: see its logs");
                    }
                    preview.setUpdated(this.instantFactory.now());
                    return this.repository.update(tenant, preview);
                })
                .then();
    }

    private static Mono<String> currentUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(a -> a instanceof graal.systems.core.InternalAuthentication ia && ia.getUser() != null)
                .map(a -> ((graal.systems.core.InternalAuthentication) a).getUser().getId());
    }
}
