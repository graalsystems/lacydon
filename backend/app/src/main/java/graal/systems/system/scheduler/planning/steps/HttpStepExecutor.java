// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.HttpTask;
import graal.systems.system.OpenedConnection;
import graal.systems.system.Task;
import graal.systems.system.domain.WorkflowCondition;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** {@code http} (ADR 0102) : one call, its status checked, its answer in the outputs. */
@Component
public class HttpStepExecutor implements StepExecutor {

    private final WorkflowHttp http;
    private final Connections connections;

    public HttpStepExecutor(WorkflowHttp http, Connections connections) {
        this.http = http;
        this.connections = connections;
    }

    @Override
    public boolean supports(Task task) {
        return task instanceof HttpTask;
    }

    @Override
    public Mono<StepResult> start(StepCall call) {
        HttpTask task = (HttpTask) call.task();
        Mono<OpenedConnection> connection = task.getConnectionId() == null ? Mono.empty() : this.connections.open(call, task.getConnectionId());
        return connection.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .flatMap(opened -> this.http.call(new WorkflowHttp.Request(opened.orElse(null), call.render(task.getUrl()),
                        task.getMethod(), call.renderPath(task.getPath()), renderAll(call, task.getQuery()), renderAll(call, task.getHeaders()),
                        body(call, task), task.getContentType(), callTimeout(task))))
                .map(reply -> judge(call, task, reply));
    }

    /** A JSON body : each rendered value is the inside of a JSON string, unless it says {@code | json} or {@code | raw}. */
    static String body(StepCall call, HttpTask task) {
        boolean json = task.getContentType() == null || task.getContentType().toLowerCase(java.util.Locale.ROOT).contains("json");
        return json ? call.render(task.getBody(), graal.systems.system.domain.WorkflowTemplate::jsonString) : call.render(task.getBody());
    }

    static Map<String, String> renderAll(StepCall call, Map<String, String> values) {
        if (values == null) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        values.forEach((k, v) -> out.put(k, call.render(v)));
        return out;
    }

    static StepResult judge(StepCall call, HttpTask task, WorkflowHttp.Reply reply) {
        Map<String, Object> outputs = reply.asOutputs();
        boolean expected = task.getExpectedStatus() == null || task.getExpectedStatus().isEmpty()
                ? reply.ok() : task.getExpectedStatus().contains(reply.status());
        if (!expected) {
            return new StepResult.Failed("HTTP " + reply.status() + " not expected", outputs);
        }
        if (task.getSuccessCondition() != null) {
            Map<String, Object> roots = new HashMap<>(call.context().roots());
            roots.put("response", reply.asResponse());
            boolean ok;
            try {
                ok = WorkflowCondition.parse(task.getSuccessCondition())
                        .evaluate(new WorkflowCondition.Context(call.context().steps(), roots));
            } catch (IllegalArgumentException e) {
                return new StepResult.Failed("success_condition: " + e.getMessage(), outputs);
            }
            if (!ok) {
                return new StepResult.Failed("success_condition is false (HTTP " + reply.status() + ")", outputs);
            }
        }
        return new StepResult.Done(outputs, "HTTP " + reply.status());
    }
}
