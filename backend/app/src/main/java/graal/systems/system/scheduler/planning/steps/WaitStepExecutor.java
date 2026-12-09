// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.LogicalDate;
import graal.systems.system.OpenedConnection;
import graal.systems.system.Task;
import graal.systems.system.WaitTask;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.domain.WorkflowCondition;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code wait} sensors (ADR 0102) : the condition is checked at each poll, every {@code poke_interval_seconds}. The step
 * timeout ends the wait (failed, or skipped with {@code soft_fail}) ; that is the engine's part.
 */
@Component
public class WaitStepExecutor implements StepExecutor {

    static final Set<String> SUCCESS = Set.of("complete", "completed", "succeeded");

    private final WorkflowHttp http;
    private final Connections connections;
    private final ObjectProvider<BucketManagerInputPort> buckets;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final ObjectProvider<WorkflowRepositoryAdapter> workflows;

    public WaitStepExecutor(WorkflowHttp http, Connections connections, ObjectProvider<BucketManagerInputPort> buckets,
                            ObjectProvider<JobManagerInputPort> jobs, ObjectProvider<WorkflowRepositoryAdapter> workflows) {
        this.http = http;
        this.connections = connections;
        this.buckets = buckets;
        this.jobs = jobs;
        this.workflows = workflows;
    }

    @Override
    public boolean supports(Task task) {
        return task instanceof WaitTask;
    }

    @Override
    public Duration callTimeout(Task task) {
        return Duration.ofSeconds(60);
    }

    static Duration interval(WaitTask task) {
        return Duration.ofSeconds(task.getPokeIntervalSeconds() == null ? 60 : task.getPokeIntervalSeconds());
    }

    @Override
    public Mono<StepResult> start(StepCall call) {
        WaitTask task = (WaitTask) call.task();
        int poke = call.state().get("pokes") instanceof Number n ? n.intValue() + 1 : 1;
        Map<String, Object> state = new LinkedHashMap<>(call.state());
        state.put("pokes", poke);
        Mono<StepResult> check = switch (task.getSensor()) {
            case WaitTask.HTTP -> http(call, task, state, poke);
            case WaitTask.OBJECT -> object(call, task, state, poke);
            default -> run(call, task, state, poke);
        };
        return check;
    }

    private static StepResult notYet(WaitTask task, Map<String, Object> state, int poke, String why) {
        return new StepResult.Pending(state, "check " + poke + ": " + why, interval(task));
    }

    private Mono<StepResult> http(StepCall call, WaitTask task, Map<String, Object> state, int poke) {
        Mono<OpenedConnection> connection = task.getConnectionId() == null ? Mono.empty() : this.connections.open(call, task.getConnectionId());
        return connection.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .flatMap(opened -> this.http.call(new WorkflowHttp.Request(opened.orElse(null), call.render(task.getUrl()), "GET",
                        call.renderPath(task.getPath()), null, null, null, null, callTimeout(task))))
                .map(reply -> {
                    boolean met;
                    if (task.getCondition() == null) {
                        met = reply.ok();
                    } else {
                        Map<String, Object> roots = new HashMap<>(call.context().roots());
                        roots.put("response", reply.asResponse());
                        try {
                            met = WorkflowCondition.parse(task.getCondition()).evaluate(new WorkflowCondition.Context(call.context().steps(), roots));
                        } catch (IllegalArgumentException e) {
                            // An answer that does not fit the condition yet (an absent field) : not met.
                            met = false;
                        }
                    }
                    return met ? new StepResult.Done(reply.asOutputs(), "condition met at check " + poke)
                            : notYet(task, state, poke, "HTTP " + reply.status() + ", condition not met");
                })
                .onErrorResume(java.io.IOException.class, e -> Mono.just(notYet(task, state, poke, "unreachable")));
    }

    private Mono<StepResult> object(StepCall call, WaitTask task, Map<String, Object> state, int poke) {
        BucketManagerInputPort port = this.buckets.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("buckets"));
        }
        String prefix = call.render(task.getPrefix());
        int min = task.getMinCount() == null ? 1 : task.getMinCount();
        return port.findBucketByBucketId(call.tenant(), task.getBucketId())
                .switchIfEmpty(Mono.error(() -> new IllegalArgumentException("bucket " + task.getBucketId() + " not found")))
                .flatMapMany(bucket -> port.getChildren(call.tenant(), bucket, prefix))
                .filter(file -> !file.isDirectory())
                .take(1000)
                .map(file -> file.getName())
                .collectList()
                .map(keys -> {
                    if (keys.size() < min) {
                        return notYet(task, state, poke, keys.size() + "/" + min + " object(s) under " + prefix);
                    }
                    Map<String, Object> outputs = new LinkedHashMap<>();
                    outputs.put("count", keys.size());
                    outputs.put("keys", keys.size() > 100 ? keys.subList(0, 100) : keys);
                    outputs.put("prefix", prefix);
                    return (StepResult) new StepResult.Done(outputs, keys.size() + " object(s) under " + prefix);
                });
    }

    /** The instant after which a run of the observed job or workflow counts. */
    static Instant since(StepCall call, WaitTask task) {
        String since = task.getSince() == null ? "run_start" : task.getSince();
        return switch (since) {
            case "run_start" -> call.run().getCreated() == null ? call.now() : call.run().getCreated();
            case "logical_date" -> LogicalDate.of(call.run()).map(text -> {
                try {
                    return Instant.parse(text);
                } catch (RuntimeException e) {
                    return call.run().getCreated();
                }
            }).orElse(call.run().getCreated());
            default -> call.now().minus(Duration.parse(since));
        };
    }

    private Mono<StepResult> run(StepCall call, WaitTask task, Map<String, Object> state, int poke) {
        Instant since = since(call, task);
        Flux<Map<String, Object>> runs;
        String what;
        if (task.getJobId() != null) {
            JobManagerInputPort port = this.jobs.getIfAvailable();
            what = "job " + task.getJobId();
            runs = port == null ? Flux.empty() : port.findJobByJobId(call.tenant(), task.getJobId())
                    .filter(job -> call.projectId().equals(job.getProjectId()))
                    .flatMapMany(job -> port.findRunsByJobId(call.tenant(), job.getId()))
                    .map(r -> observed(r.getId(), r.getStatus(), r.getUpdated() == null ? r.getCreated() : r.getUpdated()));
        } else {
            WorkflowRepositoryAdapter port = this.workflows.getIfAvailable();
            what = "workflow " + task.getWorkflowId();
            runs = port == null ? Flux.empty() : port.findWorkflowById(call.tenant(), task.getWorkflowId())
                    .filter(workflow -> call.projectId().equals(workflow.getProjectId()))
                    .flatMapMany(workflow -> port.findRunsByWorkflowId(call.tenant(), workflow))
                    .filter(r -> !r.getId().equals(call.run().getId()))
                    .map(r -> observed(r.getId(), r.getStatus(), r.getUpdated() == null ? r.getCreated() : r.getUpdated()));
        }
        return runs
                .filter(r -> r.get("status") != null && SUCCESS.contains(String.valueOf(r.get("status")).toLowerCase(Locale.ROOT)))
                .filter(r -> r.get("finished") instanceof Instant at && !at.isBefore(since))
                .collectList()
                .map(found -> {
                    if (found.isEmpty()) {
                        return notYet(task, state, poke, "no successful run of " + what + " since " + since);
                    }
                    Map<String, Object> latest = found.stream().max((a, b) -> ((Instant) a.get("finished")).compareTo((Instant) b.get("finished"))).get();
                    Map<String, Object> outputs = new LinkedHashMap<>();
                    outputs.put("run_id", latest.get("run_id"));
                    outputs.put("status", latest.get("status"));
                    outputs.put("finished", String.valueOf(latest.get("finished")));
                    return (StepResult) new StepResult.Done(outputs, what + " succeeded (run " + latest.get("run_id") + ")");
                });
    }

    private static Map<String, Object> observed(String id, String status, Instant finished) {
        Map<String, Object> out = new HashMap<>();
        out.put("run_id", id);
        out.put("status", status);
        out.put("finished", finished);
        return out;
    }
}
