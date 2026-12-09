// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.InferenceTask;
import graal.systems.system.OpenedConnection;
import graal.systems.system.Task;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.WorkflowAiAdapter;
import graal.systems.system.port.EndpointManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code inference} (ADR 0102) : a serving endpoint of the project (the relay of ADR 0063), the LLM gateway, an
 * OpenAI-compatible server or an Open Inference Protocol V2 server reached by a connection. For {@code openai} the
 * path is the connection's {@code path} (default {@code /v1}) followed by {@code /chat/completions},
 * {@code /embeddings} or {@code /completions} ; for {@code kserve_v2}, {@code /v2/models/<model>/infer}.
 */
@Component
public class InferenceStepExecutor implements StepExecutor {

    private final ObjectProvider<EndpointManagerInputPort> endpoints;
    private final ObjectProvider<ProjectRepositoryAdapter> projects;
    private final ObjectProvider<WorkflowAiAdapter> ai;
    private final WorkflowHttp http;
    private final Connections connections;

    public InferenceStepExecutor(ObjectProvider<EndpointManagerInputPort> endpoints, ObjectProvider<ProjectRepositoryAdapter> projects,
                                 ObjectProvider<WorkflowAiAdapter> ai, WorkflowHttp http, Connections connections) {
        this.endpoints = endpoints;
        this.projects = projects;
        this.ai = ai;
        this.http = http;
        this.connections = connections;
    }

    @Override
    public boolean supports(Task task) {
        return task instanceof InferenceTask;
    }

    @Override
    public Mono<StepResult> start(StepCall call) {
        InferenceTask task = (InferenceTask) call.task();
        return switch (task.getProvider()) {
            case InferenceTask.ENDPOINT -> endpoint(call, task);
            case InferenceTask.KSERVE_V2 -> this.connections.open(call, task.getConnectionId())
                    .flatMap(c -> this.http.json(c, "POST", "/v2/models/" + URLEncoder.encode(task.getModel(), StandardCharsets.UTF_8) + "/infer",
                            jsonValue(call.value(task.getInput())), callTimeout(task)))
                    .map(InferenceStepExecutor::judge);
            case InferenceTask.OPENAI -> this.connections.open(call, task.getConnectionId()).flatMap(c -> openai(call, task, c));
            default -> llm(call, task);
        };
    }

    /** A rendered input : a JSON value when it is text holding JSON. */
    static Object jsonValue(Object value) {
        if (value instanceof String text) {
            String trimmed = text.strip();
            if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("\"")) {
                try {
                    return WorkflowHttp.mapper().readValue(trimmed, Object.class);
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("input is not valid JSON once rendered");
                }
            }
        }
        return value;
    }

    private Mono<StepResult> endpoint(StepCall call, InferenceTask task) {
        EndpointManagerInputPort port = this.endpoints.getIfAvailable();
        ProjectRepositoryAdapter repository = this.projects.getIfAvailable();
        if (port == null || repository == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("endpoints"));
        }
        Object input = jsonValue(call.value(task.getInput()));
        if (!(input instanceof Map)) {
            return Mono.just(StepResult.failed("input must render a JSON object (V2 tensors, dataframe_split, instances)"));
        }
        JsonNode body = WorkflowHttp.mapper().valueToTree(input);
        return repository.findProjectById(call.tenant(), call.projectId())
                .flatMap(project -> port.callProxyInfer(call.tenant(), project, task.getEndpointId(), body))
                .map(answer -> {
                    Map<String, Object> outputs = new LinkedHashMap<>();
                    outputs.put("response", WorkflowHttp.keep(WorkflowHttp.mapper().convertValue(answer, Object.class)));
                    return (StepResult) new StepResult.Done(outputs, "endpoint " + task.getEndpointId());
                });
    }

    private static String operation(InferenceTask task) {
        return task.getOperation() == null ? "chat" : task.getOperation();
    }

    @SuppressWarnings("unchecked")
    static List<Object> messages(StepCall call, InferenceTask task) {
        Object input = task.getInput() == null ? null : jsonValue(call.value(task.getInput()));
        if (input instanceof List<?> list) {
            return (List<Object>) list;
        }
        String prompt = call.render(task.getPrompt());
        if (prompt == null && input instanceof String text) {
            prompt = text;
        }
        List<Object> messages = new ArrayList<>();
        messages.add(Map.of("role", "user", "content", prompt == null ? "" : prompt));
        return messages;
    }

    @SuppressWarnings("unchecked")
    static List<String> inputs(StepCall call, InferenceTask task) {
        Object input = task.getInput() == null ? call.render(task.getPrompt()) : jsonValue(call.value(task.getInput()));
        if (input instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            list.forEach(v -> out.add(String.valueOf(v)));
            return out;
        }
        return List.of(input == null ? "" : String.valueOf(input));
    }

    private Mono<StepResult> llm(StepCall call, InferenceTask task) {
        WorkflowAiAdapter port = this.ai.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("ai.llm-gateway"));
        }
        if ("embeddings".equals(operation(task))) {
            return port.embeddings(call.tenant(), call.projectId(), call.workflow().getId(), task.getModel(), inputs(call, task))
                    .map(answer -> {
                        Map<String, Object> outputs = new LinkedHashMap<>(answer);
                        outputs.put("embeddings", WorkflowHttp.keep(answer.get("embeddings")));
                        return (StepResult) new StepResult.Done(outputs, "model " + answer.get("model"));
                    });
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (task.getModel() != null) {
            body.put("model", task.getModel());
        }
        body.put("messages", messages(call, task));
        return port.chat(call.tenant(), call.projectId(), call.workflow().getId(), body).map(answer -> {
            Map<String, Object> outputs = new LinkedHashMap<>();
            outputs.put("text", WorkflowHttp.keep(answer.get("text")));
            outputs.put("model", answer.get("model"));
            outputs.put("prompt_tokens", answer.get("prompt_tokens"));
            outputs.put("completion_tokens", answer.get("completion_tokens"));
            return (StepResult) new StepResult.Done(outputs, "model " + answer.get("model"));
        });
    }

    private Mono<StepResult> openai(StepCall call, InferenceTask task, OpenedConnection connection) {
        String prefix = connection.connection().getPath() == null || connection.connection().getPath().isBlank()
                || "/".equals(connection.connection().getPath()) ? "/v1" : connection.connection().getPath().replaceAll("/+$", "");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", task.getModel());
        String path;
        switch (operation(task)) {
            case "embeddings" -> {
                path = prefix + "/embeddings";
                body.put("input", inputs(call, task));
            }
            case "completions" -> {
                path = prefix + "/completions";
                body.put("prompt", call.render(task.getPrompt()));
            }
            default -> {
                path = prefix + "/chat/completions";
                body.put("messages", messages(call, task));
            }
        }
        return this.http.json(connection, "POST", path, body, callTimeout(task)).map(reply -> {
            StepResult result = judge(reply);
            if (result instanceof StepResult.Done done && reply.body() instanceof Map<?, ?> answer) {
                Map<String, Object> outputs = new LinkedHashMap<>(done.outputs());
                if (answer.get("choices") instanceof List<?> choices && !choices.isEmpty() && choices.getFirst() instanceof Map<?, ?> first) {
                    Object text = first.get("message") instanceof Map<?, ?> m ? m.get("content") : first.get("text");
                    if (text != null) {
                        outputs.put("text", WorkflowHttp.keep(String.valueOf(text)));
                    }
                }
                if (answer.get("data") instanceof List<?> data) {
                    outputs.put("embeddings_count", data.size());
                }
                return new StepResult.Done(outputs, done.progress());
            }
            return result;
        });
    }

    static StepResult judge(WorkflowHttp.Reply reply) {
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put("response", WorkflowHttp.keep(reply.body()));
        if (!reply.ok()) {
            return new StepResult.Failed("inference server answered HTTP " + reply.status(), outputs);
        }
        return new StepResult.Done(outputs, "HTTP " + reply.status());
    }
}
