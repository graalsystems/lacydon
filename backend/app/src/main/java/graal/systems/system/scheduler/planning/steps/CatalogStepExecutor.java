// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.CatalogTask;
import graal.systems.system.OpenedConnection;
import graal.systems.system.Task;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code catalog} with OpenMetadata (ADR 0102), through an http connection whose base URL is the server root and whose
 * secret is the JWT of a bot (bearer). REST API {@code /api/v1} of OpenMetadata 1.x : ingestion pipelines (by FQN, trigger,
 * {@code pipelineStatus}), entities by name, data quality test cases ({@code testCaseResult}), lineage.
 */
@Component
public class CatalogStepExecutor implements StepExecutor {

    private static final Map<String, String> PLURALS = Map.of("table", "tables", "topic", "topics", "dashboard", "dashboards",
            "pipeline", "pipelines", "mlmodel", "mlmodels", "container", "containers");

    private final WorkflowHttp http;
    private final Connections connections;

    public CatalogStepExecutor(WorkflowHttp http, Connections connections) {
        this.http = http;
        this.connections = connections;
    }

    @Override
    public boolean supports(Task task) {
        return task instanceof CatalogTask;
    }

    private static String encode(String fqn) {
        return URLEncoder.encode(fqn, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String type(CatalogTask task) {
        return task.getEntityType() == null ? "table" : task.getEntityType();
    }

    private static Duration interval(CatalogTask task) {
        return Duration.ofSeconds(task.getPollIntervalSeconds() == null ? 30 : task.getPollIntervalSeconds());
    }

    @Override
    public Mono<StepResult> start(StepCall call) {
        CatalogTask task = (CatalogTask) call.task();
        return this.connections.open(call, task.getConnectionId()).flatMap(c -> switch (task.getAction()) {
            case "run_ingestion" -> trigger(call, task, c);
            case "get_entity" -> entity(call, task, c);
            case "check_quality" -> quality(call, task, c);
            default -> lineage(call, task, c);
        });
    }

    @Override
    public Mono<StepResult> poll(StepCall call) {
        CatalogTask task = (CatalogTask) call.task();
        return this.connections.open(call, task.getConnectionId()).flatMap(c -> pipelineStatus(call, task, c));
    }

    private static StepResult refused(String what, WorkflowHttp.Reply reply) {
        return new StepResult.Failed("OpenMetadata " + what + ": HTTP " + reply.status(), reply.asOutputs());
    }

    // ---------------------------------------------------------------- run_ingestion

    private Mono<StepResult> trigger(StepCall call, CatalogTask task, OpenedConnection c) {
        String fqn = call.render(task.getPipeline());
        return this.http.json(c, "GET", "/api/v1/services/ingestionPipelines/name/" + encode(fqn), null, callTimeout(task))
                .flatMap(found -> {
                    if (!found.ok() || !(found.body() instanceof Map<?, ?> pipeline) || pipeline.get("id") == null) {
                        return Mono.just(refused("ingestion pipeline " + fqn, found));
                    }
                    String id = String.valueOf(pipeline.get("id"));
                    long triggeredAt = call.now().toEpochMilli();
                    return this.http.json(c, "POST", "/api/v1/services/ingestionPipelines/trigger/" + encode(id), Map.of(), callTimeout(task))
                            .map(reply -> {
                                if (!reply.ok()) {
                                    return refused("trigger of " + fqn, reply);
                                }
                                Map<String, Object> outputs = new LinkedHashMap<>();
                                outputs.put("pipeline_id", id);
                                outputs.put("pipeline", fqn);
                                if (Boolean.FALSE.equals(task.getWait())) {
                                    outputs.put("state", "triggered");
                                    return new StepResult.Done(outputs, "ingestion triggered");
                                }
                                Map<String, Object> state = new LinkedHashMap<>(outputs);
                                state.put("triggered_at", triggeredAt);
                                return new StepResult.Pending(state, "ingestion " + fqn + " triggered", interval(task));
                            });
                });
    }

    private Mono<StepResult> pipelineStatus(StepCall call, CatalogTask task, OpenedConnection c) {
        String fqn = call.stateText("pipeline");
        long triggeredAt = call.state().get("triggered_at") instanceof Number n ? n.longValue() : call.now().toEpochMilli();
        String path = "/api/v1/services/ingestionPipelines/" + encode(fqn) + "/pipelineStatus";
        Map<String, String> query = Map.of("startTs", String.valueOf(triggeredAt - 60_000), "endTs", String.valueOf(call.now().toEpochMilli() + 60_000));
        return this.http.call(new WorkflowHttp.Request(c, null, "GET", path, query, null, null, null, callTimeout(task)))
                .map(reply -> judgeStatus(task, call.state(), reply));
    }

    static StepResult judgeStatus(CatalogTask task, Map<String, Object> state, WorkflowHttp.Reply reply) {
        if (!reply.ok() || !(reply.body() instanceof Map<?, ?> body)) {
            return new StepResult.Pending(state, "OpenMetadata answered HTTP " + reply.status(), interval(task));
        }
        Map<?, ?> latest = null;
        long latestTs = Long.MIN_VALUE;
        if (body.get("data") instanceof List<?> data) {
            for (Object entry : data) {
                if (entry instanceof Map<?, ?> run) {
                    long ts = run.get("timestamp") instanceof Number n ? n.longValue()
                            : run.get("startDate") instanceof Number n2 ? n2.longValue() : 0;
                    if (ts >= latestTs) {
                        latestTs = ts;
                        latest = run;
                    }
                }
            }
        }
        if (latest == null) {
            return new StepResult.Pending(state, "waiting for the ingestion run to start", interval(task));
        }
        String pipelineState = String.valueOf(latest.get("pipelineState"));
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put("pipeline_id", state.get("pipeline_id"));
        outputs.put("pipeline", state.get("pipeline"));
        outputs.put("state", pipelineState);
        outputs.put("run_id", latest.get("runId"));
        return switch (pipelineState) {
            case "success" -> new StepResult.Done(outputs, "ingestion success");
            case "failed", "partialSuccess" -> new StepResult.Failed("ingestion " + state.get("pipeline") + " ended " + pipelineState, outputs);
            default -> new StepResult.Pending(state, "ingestion " + pipelineState, interval(task));
        };
    }

    // ---------------------------------------------------------------- get_entity

    private Mono<StepResult> entity(StepCall call, CatalogTask task, OpenedConnection c) {
        String fqn = call.render(task.getEntity());
        String type = type(task);
        String fields = "table".equals(type) ? "columns,tags,owners" : "tags,owners";
        return this.http.call(new WorkflowHttp.Request(c, null, "GET", "/api/v1/" + PLURALS.get(type) + "/name/" + encode(fqn),
                        Map.of("fields", fields), null, null, null, callTimeout(task)))
                .map(reply -> {
                    if (!reply.ok() || !(reply.body() instanceof Map<?, ?> entity)) {
                        return refused(type + " " + fqn, reply);
                    }
                    return new StepResult.Done(summary(entity), type + " " + fqn);
                });
    }

    static Map<String, Object> summary(Map<?, ?> entity) {
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put("id", entity.get("id"));
        outputs.put("fqn", entity.get("fullyQualifiedName"));
        outputs.put("name", entity.get("name"));
        outputs.put("description", entity.get("description"));
        if (entity.get("columns") instanceof List<?> columns) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object column : columns) {
                if (column instanceof Map<?, ?> col) {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("name", col.get("name"));
                    c.put("data_type", col.get("dataType"));
                    out.add(c);
                }
            }
            outputs.put("columns", WorkflowHttp.keep(out));
        }
        if (entity.get("tags") instanceof List<?> tags) {
            List<Object> out = new ArrayList<>();
            tags.forEach(t -> out.add(t instanceof Map<?, ?> m ? m.get("tagFQN") : t));
            outputs.put("tags", out);
        }
        if (entity.get("owners") instanceof List<?> owners) {
            List<Object> out = new ArrayList<>();
            owners.forEach(o -> out.add(o instanceof Map<?, ?> m ? m.get("name") : o));
            outputs.put("owners", out);
        }
        outputs.put("updated_at", entity.get("updatedAt"));
        outputs.values().removeIf(java.util.Objects::isNull);
        return outputs;
    }

    // ---------------------------------------------------------------- check_quality

    private Mono<StepResult> quality(StepCall call, CatalogTask task, OpenedConnection c) {
        String fqn = call.render(task.getEntity());
        Map<String, String> query = new LinkedHashMap<>();
        query.put("entityLink", "<#E::" + type(task) + "::" + fqn + ">");
        query.put("includeAllTests", "true");
        query.put("fields", "testCaseResult");
        query.put("limit", "1000");
        return this.http.call(new WorkflowHttp.Request(c, null, "GET", "/api/v1/dataQuality/testCases", query, null, null, null, callTimeout(task)))
                .map(reply -> reply.ok() && reply.body() instanceof Map<?, ?> body ? judgeQuality(task, fqn, body) : refused("test cases of " + fqn, reply));
    }

    static StepResult judgeQuality(CatalogTask task, String fqn, Map<?, ?> body) {
        int total = 0;
        int success = 0;
        int failed = 0;
        int aborted = 0;
        int queued = 0;
        List<Map<String, Object>> failures = new ArrayList<>();
        if (body.get("data") instanceof List<?> data) {
            for (Object entry : data) {
                if (!(entry instanceof Map<?, ?> test)) {
                    continue;
                }
                total++;
                Map<?, ?> result = test.get("testCaseResult") instanceof Map<?, ?> r ? r : Map.of();
                String status = String.valueOf(result.get("testCaseStatus"));
                switch (status) {
                    case "Success" -> success++;
                    case "Failed" -> {
                        failed++;
                        if (failures.size() < 50) {
                            Map<String, Object> f = new LinkedHashMap<>();
                            f.put("name", test.get("name"));
                            f.put("result", result.get("result"));
                            failures.add(f);
                        }
                    }
                    case "Aborted" -> aborted++;
                    default -> queued++;
                }
            }
        }
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put("entity", fqn);
        outputs.put("total", total);
        outputs.put("success", success);
        outputs.put("failed", failed);
        outputs.put("aborted", aborted);
        outputs.put("queued", queued);
        outputs.put("failures", failures);
        int tolerated = task.getMaxFailures() == null ? 0 : task.getMaxFailures();
        return failed > tolerated
                ? new StepResult.Failed(failed + " data quality test(s) failed on " + fqn + " (tolerated: " + tolerated + ")", outputs)
                : new StepResult.Done(outputs, success + "/" + total + " tests passed");
    }

    // ---------------------------------------------------------------- add_lineage

    private Mono<String> idOf(OpenedConnection c, CatalogTask task, String fqn) {
        return this.http.json(c, "GET", "/api/v1/" + PLURALS.get(type(task)) + "/name/" + encode(fqn), null, callTimeout(task))
                .flatMap(reply -> reply.ok() && reply.body() instanceof Map<?, ?> entity && entity.get("id") != null
                        ? Mono.just(String.valueOf(entity.get("id")))
                        : Mono.error(new IllegalArgumentException("OpenMetadata " + type(task) + " " + fqn + ": HTTP " + reply.status())));
    }

    private Mono<StepResult> lineage(StepCall call, CatalogTask task, OpenedConnection c) {
        String target = call.render(task.getEntity());
        List<String> upstream = task.getUpstream().stream().map(call::render).toList();
        return idOf(c, task, target).flatMap(to -> Flux.fromIterable(upstream)
                        .concatMap(from -> idOf(c, task, from).flatMap(fromId -> this.http.json(c, "PUT", "/api/v1/lineage",
                                Map.of("edge", Map.of("fromEntity", Map.of("id", fromId, "type", type(task)),
                                        "toEntity", Map.of("id", to, "type", type(task)))), callTimeout(task))
                                .flatMap(reply -> reply.ok() ? Mono.just(from)
                                        : Mono.error(new IllegalArgumentException("OpenMetadata lineage " + from + " -> " + target + ": HTTP " + reply.status())))))
                        .collectList())
                .map(edges -> {
                    Map<String, Object> outputs = new LinkedHashMap<>();
                    outputs.put("entity", target);
                    outputs.put("edges", edges.size());
                    outputs.put("upstream", edges);
                    return (StepResult) new StepResult.Done(outputs, edges.size() + " lineage edge(s)");
                })
                .onErrorResume(IllegalArgumentException.class, e -> Mono.just(StepResult.failed(e.getMessage())));
    }
}
