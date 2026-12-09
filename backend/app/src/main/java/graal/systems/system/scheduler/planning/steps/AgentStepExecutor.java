// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.AgentTask;
import graal.systems.system.OpenedConnection;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Task;
import graal.systems.system.adapter.WorkflowAiAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@code agent} (ADR 0102).
 * <ul>
 *   <li>{@code llm} : a completion through the LLM gateway, the passages of a RAG index of the project added to the
 *   prompt ; {@code output_format: json} asks for a JSON object and fails when the answer is not one ;</li>
 *   <li>{@code a2a} : an Agent2Agent JSON-RPC {@code message/send}, then {@code tasks/get} while the task works.</li>
 * </ul>
 * Any other provider fails the attempt with an error that names it (ADR 0102 §7) : a workflow written before a
 * provider was withdrawn never falls back to {@code llm}, it stops where the reader can see why.
 */
@Component
public class AgentStepExecutor implements StepExecutor {

    static final Set<String> A2A_DONE = Set.of("completed");
    static final Set<String> A2A_FAILED = Set.of("failed", "rejected", "canceled", "cancelled", "input-required", "auth-required", "unknown");

    private final ObjectProvider<WorkflowAiAdapter> ai;
    private final WorkflowHttp http;
    private final Connections connections;

    public AgentStepExecutor(ObjectProvider<WorkflowAiAdapter> ai, WorkflowHttp http, Connections connections) {
        this.ai = ai;
        this.http = http;
        this.connections = connections;
    }

    @Override
    public boolean supports(Task task) {
        return task instanceof AgentTask;
    }

    private static String provider(AgentTask task) {
        return task.getProvider() == null ? AgentTask.LLM : task.getProvider();
    }

    private static Duration interval(AgentTask task) {
        return Duration.ofSeconds(task.getPollIntervalSeconds() == null ? 30 : task.getPollIntervalSeconds());
    }

    @Override
    public Mono<StepResult> start(StepCall call) {
        AgentTask task = (AgentTask) call.task();
        return switch (provider(task)) {
            case AgentTask.LLM -> llm(call, task);
            case AgentTask.A2A -> this.connections.open(call, task.getConnectionId()).flatMap(c -> sendMessage(call, task, c));
            default -> Mono.error(unknownProvider(task));
        };
    }

    @Override
    public Mono<StepResult> poll(StepCall call) {
        AgentTask task = (AgentTask) call.task();
        return switch (provider(task)) {
            case AgentTask.LLM -> start(call);
            case AgentTask.A2A -> this.connections.open(call, task.getConnectionId()).flatMap(c -> pollTask(call, task, c));
            default -> Mono.error(unknownProvider(task));
        };
    }

    /**
     * The step names a provider the platform does not have (ADR 0102 §7) : the attempt fails, the message names the
     * step, the provider and the ones that exist. {@code WorkflowDag} refuses it first, at write time and when a run
     * starts ; this is the last line, for a run already in flight.
     */
    static RuntimeException unknownProvider(AgentTask task) {
        return StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : provider « "
                + task.getProvider() + " » inconnu (" + String.join(", ", new java.util.TreeSet<>(AgentTask.PROVIDERS)) + ")");
    }

    // ---------------------------------------------------------------- llm

    private Mono<StepResult> llm(StepCall call, AgentTask task) {
        WorkflowAiAdapter port = this.ai.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("ai.llm-gateway"));
        }
        String prompt = call.render(task.getPrompt());
        Mono<List<String>> passages = task.getRagIndexId() == null ? Mono.just(List.of())
                : port.retrieve(call.tenant(), call.projectId(), task.getRagIndexId(), prompt.length() > 4000 ? prompt.substring(0, 4000) : prompt, 5);
        return passages.flatMap(found -> {
            List<Map<String, Object>> messages = new ArrayList<>();
            String system = call.render(task.getSystem());
            if (system != null && !system.isBlank()) {
                messages.add(Map.of("role", "system", "content", system));
            }
            String content = prompt;
            if (!found.isEmpty()) {
                StringBuilder context = new StringBuilder("Context (passages of the project's documents):\n");
                for (int i = 0; i < found.size(); i++) {
                    context.append("[").append(i + 1).append("] ").append(found.get(i)).append("\n");
                }
                content = context + "\n" + prompt;
            }
            messages.add(Map.of("role", "user", "content", content));
            Map<String, Object> body = new LinkedHashMap<>();
            if (task.getModel() != null) {
                body.put("model", task.getModel());
            }
            body.put("messages", messages);
            if (task.getTemperature() != null) {
                body.put("temperature", task.getTemperature());
            }
            if (task.getMaxTokens() != null) {
                body.put("max_tokens", task.getMaxTokens());
            }
            boolean json = "json".equals(task.getOutputFormat());
            if (json) {
                body.put("response_format", Map.of("type", "json_object"));
            }
            return port.chat(call.tenant(), call.projectId(), call.workflow().getId(), body).map(answer -> {
                Map<String, Object> outputs = new LinkedHashMap<>();
                String text = answer.get("text") == null ? "" : String.valueOf(answer.get("text"));
                outputs.put("text", WorkflowHttp.keep(text));
                outputs.put("model", answer.get("model"));
                outputs.put("prompt_tokens", answer.get("prompt_tokens"));
                outputs.put("completion_tokens", answer.get("completion_tokens"));
                if (!found.isEmpty()) {
                    outputs.put("passages", found.size());
                }
                if (json) {
                    Object parsed = parseJson(text);
                    if (parsed == null) {
                        return new StepResult.Failed("the agent did not answer a JSON object", outputs);
                    }
                    outputs.put("json", WorkflowHttp.keep(parsed));
                }
                return (StepResult) new StepResult.Done(outputs, answer.get("model") == null ? null : "model " + answer.get("model"));
            });
        });
    }

    static Object parseJson(String text) {
        String trimmed = text == null ? "" : text.strip();
        if (trimmed.startsWith("```")) {
            int first = trimmed.indexOf('\n');
            int last = trimmed.lastIndexOf("```");
            if (first > 0 && last > first) {
                trimmed = trimmed.substring(first + 1, last).strip();
            }
        }
        try {
            Object value = WorkflowHttp.mapper().readValue(trimmed, Object.class);
            return value instanceof Map || value instanceof List ? value : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- A2A

    private static String path(AgentTask task) {
        return task.getPath() == null || task.getPath().isBlank() ? "/" : task.getPath();
    }

    private Mono<StepResult> sendMessage(StepCall call, AgentTask task, OpenedConnection connection) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("kind", "message");
        message.put("role", "user");
        message.put("messageId", UUID.randomUUID().toString());
        message.put("parts", List.of(Map.of("kind", "text", "text", call.render(task.getPrompt()))));
        Map<String, Object> rpc = Map.of("jsonrpc", "2.0", "id", UUID.randomUUID().toString(), "method", "message/send",
                "params", Map.of("message", message));
        return this.http.json(connection, "POST", path(task), rpc, callTimeout(task)).map(reply -> judgeA2a(task, reply, Map.of()));
    }

    private Mono<StepResult> pollTask(StepCall call, AgentTask task, OpenedConnection connection) {
        String id = call.stateText("task_id");
        if (id == null) {
            return Mono.just(StepResult.failed("A2A task lost"));
        }
        Map<String, Object> rpc = Map.of("jsonrpc", "2.0", "id", UUID.randomUUID().toString(), "method", "tasks/get",
                "params", Map.of("id", id));
        return this.http.json(connection, "POST", path(task), rpc, callTimeout(task)).map(reply -> judgeA2a(task, reply, call.state()));
    }

    static StepResult judgeA2a(AgentTask task, WorkflowHttp.Reply reply, Map<String, Object> previous) {
        if (!reply.ok() || !(reply.body() instanceof Map<?, ?> body)) {
            return new StepResult.Failed("A2A agent answered HTTP " + reply.status(), reply.asOutputs());
        }
        if (body.get("error") instanceof Map<?, ?> error) {
            return new StepResult.Failed("A2A error " + error.get("code") + ": " + error.get("message"), null);
        }
        if (!(body.get("result") instanceof Map<?, ?> result)) {
            return new StepResult.Failed("A2A answer without result", null);
        }
        Map<String, Object> outputs = new LinkedHashMap<>();
        if ("message".equals(result.get("kind"))) {
            outputs.put("state", "completed");
            outputs.put("text", WorkflowHttp.keep(text(result.get("parts"))));
            return new StepResult.Done(outputs, "A2A message");
        }
        String state = result.get("status") instanceof Map<?, ?> status ? String.valueOf(status.get("state")) : "unknown";
        outputs.put("task_id", result.get("id"));
        outputs.put("state", state);
        StringBuilder text = new StringBuilder();
        if (result.get("status") instanceof Map<?, ?> status && status.get("message") instanceof Map<?, ?> m) {
            text.append(text(m.get("parts")));
        }
        List<Object> artifacts = new ArrayList<>();
        if (result.get("artifacts") instanceof List<?> list) {
            for (Object artifact : list) {
                if (artifact instanceof Map<?, ?> a) {
                    String content = text(a.get("parts"));
                    artifacts.add(Map.of("name", String.valueOf(a.get("name")), "text", content));
                    if (!content.isEmpty()) {
                        text.append(text.isEmpty() ? "" : "\n").append(content);
                    }
                }
            }
        }
        outputs.put("text", WorkflowHttp.keep(text.toString()));
        if (!artifacts.isEmpty()) {
            outputs.put("artifacts", WorkflowHttp.keep(artifacts));
        }
        if (A2A_DONE.contains(state)) {
            return new StepResult.Done(outputs, "A2A task " + state);
        }
        if (A2A_FAILED.contains(state)) {
            return new StepResult.Failed("A2A task " + state, outputs);
        }
        Map<String, Object> next = new LinkedHashMap<>(previous);
        next.put("task_id", result.get("id"));
        return new StepResult.Pending(next, "A2A task " + state, interval(task));
    }

    private static String text(Object parts) {
        StringBuilder out = new StringBuilder();
        if (parts instanceof List<?> list) {
            for (Object part : list) {
                if (part instanceof Map<?, ?> p && p.get("text") != null) {
                    out.append(out.isEmpty() ? "" : "\n").append(p.get("text"));
                } else if (part instanceof Map<?, ?> p && p.get("data") != null) {
                    out.append(out.isEmpty() ? "" : "\n").append(WorkflowHttp.mapper().writeValueAsString(p.get("data")));
                }
            }
        }
        return out.toString();
    }
}
