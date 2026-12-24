package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.ChatOutcome;
import graal.systems.ai.LlmCaller;
import graal.systems.ai.adapter.CatalogAdapter;
import graal.systems.ai.adapter.DataQueryAdapter;
import graal.systems.ai.adapter.LowCodeVerifierAdapter;
import graal.systems.ai.port.AssistantInputPort;
import graal.systems.ai.port.LlmGatewayInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.lowcode.LowCodeLanguages;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The graal assistants, all on the gateway ({@code /llm/use} permission on the project, budget and
 * masking of the project, a line in the usage log) — ADR 0080 §5.
 *
 * <ul>
 *   <li><strong>Code assistant</strong> (F6.3): complete at the cursor, explain, generate;</li>
 *   <li><strong>Pipeline described in natural language</strong> (F2.6): a low-code DAG proposed by the
 *       model, constrained by the schema guide ({@code ai/lowcode-guide.txt}, drawn from
 *       {@code lowcode-dag.schema.json}), cleaned (never a cleartext S3 credential), checked
 *       (unique identifiers, known dependencies, no cycle), then VERIFIED by the engine; a failed
 *       report is handed back to the model once so that it can fix it;</li>
 *   <li><strong>Dataset documentation</strong> (F5.6): catalog schema + sample
 *       read under the caller's permissions + profile computed here → proposed description, marked
 *       "generated"; writing it to the catalog requires {@code apply: true} (and {@code /catalog/edit}), and
 *       a human then approves it.</li>
 * </ul>
 */
@Slf4j
@Service
public class AssistantManager implements AssistantInputPort {

    static final Set<String> MODES = Set.of("complete", "explain", "generate");
    static final Pattern FENCE = Pattern.compile("(?s)```[a-zA-Z0-9_+-]*\\n?(.*?)```");
    static final Pattern S3_KEYS = Pattern.compile("(?i)^(access_key|secret_key|endpoint|session_token)$");

    /** The mark of a description written by the assistant, as long as no human has approved it. */
    public static final String GENERATED_FLAG = "graal.ai.description";

    private final LlmGatewayInputPort gateway;
    private final LowCodeVerifierAdapter verifier;
    private final CatalogAdapter catalog;
    private final DataQueryAdapter data;
    private final JsonMapper json;
    private final String guide;
    private Clock clock = Clock.systemUTC();

    public AssistantManager(LlmGatewayInputPort gateway, LowCodeVerifierAdapter verifier, CatalogAdapter catalog,
                            DataQueryAdapter data, JsonMapper json) {
        this.gateway = gateway;
        this.verifier = verifier;
        this.catalog = catalog;
        this.data = data;
        this.json = json;
        try {
            this.guide = new ClassPathResource("ai/lowcode-guide.txt").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("ai/lowcode-guide.txt missing from the classpath", e);
        }
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    private static String project(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("project_id");
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    private static Map<String, Object> request(String model, double temperature, int maxTokens, String system, String user) {
        Map<String, Object> request = new LinkedHashMap<>();
        if (model != null) {
            request.put("model", model);
        }
        request.put("temperature", temperature);
        request.put("max_tokens", maxTokens);
        request.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        return request;
    }

    // --- F6.3: code assistant ----------------------------------------------------------------------

    @Override
    public Mono<CodeAssist> assistCode(Tenant tenant, Map<String, Object> body) {
        return this.gateway.caller(tenant, project(body)).flatMap(caller -> {
            String mode = String.valueOf(body.getOrDefault("mode", "generate")).toLowerCase(Locale.ROOT);
            if (!MODES.contains(mode)) {
                return Mono.error(AiException.badRequest("WRONG_TYPE_PARAMETER", "mode must be complete, explain or generate"));
            }
            String language = StringUtils.defaultIfBlank(LlmAdminManager.optionalText(body, "language", 64), "python");
            String code = LlmAdminManager.optionalText(body, "code", 100_000);
            String instruction = LlmAdminManager.optionalText(body, "instruction", 8_000);
            String model = LlmAdminManager.optionalText(body, "model", 128);
            Map<String, Object> request = switch (mode) {
                case "complete" -> {
                    if (code == null) {
                        throw AiException.badRequest("MISSING_PARAMETER", "code is mandatory to complete");
                    }
                    Integer cursor = LlmAdminManager.optionalInt(body, "cursor", 0, code.length());
                    int at = cursor == null ? code.length() : cursor;
                    yield request(model, 0.1, 256, "You complete " + language + " code. Return ONLY the continuation to insert at the cursor, "
                                    + "without repeating what comes before, with no explanation and no Markdown block.",
                            "Before the cursor:\n" + code.substring(0, at) + "\n<CURSOR>\nAfter the cursor:\n" + code.substring(at));
                }
                case "explain" -> {
                    if (code == null) {
                        throw AiException.badRequest("MISSING_PARAMETER", "code is mandatory to explain");
                    }
                    yield request(model, 0.2, 700, "You explain " + language + " code to a data engineer, briefly: "
                            + "what it does, its inputs and outputs, its risks. Answer in the language of the comments of the code, in English if there are none.", code);
                }
                default -> {
                    if (instruction == null) {
                        throw AiException.badRequest("MISSING_PARAMETER", "instruction is mandatory to generate");
                    }
                    yield request(model, 0.2, 900, "You write correct, lean " + language + " code. Return ONLY the code, "
                            + "in a single block, commented where useful, in the language of the request. Never an identifier or a secret in clear text: read them from the environment.",
                            (code == null ? "" : "Existing code:\n" + code + "\n\n") + "Request: " + instruction);
                }
            };
            return this.gateway.complete(caller, request, "assist.code." + mode).map(outcome -> {
                String text = outcome.text();
                if (!"explain".equals(mode)) {
                    text = stripFences(text);
                }
                return new CodeAssist(mode, language, text, outcome.model(), outcome.promptTokens(), outcome.completionTokens());
            });
        });
    }

    static String stripFences(String text) {
        if (text == null) {
            return "";
        }
        Matcher m = FENCE.matcher(text);
        return m.find() ? m.group(1).strip() : text.strip();
    }

    // --- F2.6: pipeline described in natural language ---------------------------------------------

    @Override
    public Mono<GeneratedPipeline> generatePipeline(Tenant tenant, Map<String, Object> body) {
        return this.gateway.caller(tenant, project(body)).flatMap(caller -> {
            String description = LlmAdminManager.requiredText(body, "description", 8_000);
            String language = StringUtils.defaultIfBlank(LlmAdminManager.optionalText(body, "language", 32), "pandas");
            if (!LowCodeLanguages.SUPPORTED_MODES.contains(language)) {
                return Mono.error(AiException.badRequest("WRONG_TYPE_PARAMETER", "language must be one of " + LowCodeLanguages.SUPPORTED_MODES));
            }
            String model = LlmAdminManager.optionalText(body, "model", 128);
            String system = "You design data pipelines for graal. Return ONLY a valid JSON object, with no text around it, "
                    + "that follows this guide:\n\n" + this.guide;
            Map<String, Object> first = request(model, 0.1, 1500, system, "Pipeline to build (engine " + language + "): " + description);
            return attempt(tenant, caller, first, language, 0, new ArrayList<>());
        });
    }

    private Mono<GeneratedPipeline> attempt(Tenant tenant, LlmCaller caller, Map<String, Object> request, String language, int round,
                                            List<String> history) {
        return this.gateway.complete(caller, request, "assist.pipeline").flatMap(outcome -> {
            Map<String, Object> dag;
            List<String> problems;
            try {
                dag = parseDag(outcome.text());
                problems = structuralProblems(dag);
            } catch (AiException e) {
                dag = null;
                problems = List.of(e.getMessage());
            }
            if (!problems.isEmpty()) {
                return retryOrGiveUp(tenant, caller, request, outcome, language, round, history, dag, problems, null);
            }
            Map<String, Object> clean = dag;
            return this.verifier.verify(tenant, language, clean)
                    .map(report -> new Object[]{report, null})
                    .onErrorResume(e -> Mono.just(new Object[]{null, e.getMessage()}))
                    .flatMap(pair -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> report = (Map<String, Object>) pair[0];
                        if (report == null) {
                            history.add("engine unavailable: " + pair[1]);
                            return Mono.just(new GeneratedPipeline(clean, "unverified", null, String.valueOf(pair[1]), outcome.model(), round + 1, history));
                        }
                        if (isValid(report)) {
                            return Mono.just(new GeneratedPipeline(clean, "valid", report, null, outcome.model(), round + 1, history));
                        }
                        return retryOrGiveUp(tenant, caller, request, outcome, language, round, history, clean, List.of(), report);
                    });
        });
    }

    private Mono<GeneratedPipeline> retryOrGiveUp(Tenant tenant, LlmCaller caller, Map<String, Object> request, ChatOutcome outcome,
                                                  String language, int round, List<String> history, Map<String, Object> dag,
                                                  List<String> problems, Map<String, Object> report) {
        String feedback = report != null ? "The engine rejects this DAG: " + this.json.writeValueAsString(report)
                : "This DAG is incorrect: " + String.join(" ; ", problems);
        history.add(feedback);
        if (round >= 1) {
            return Mono.just(new GeneratedPipeline(dag, "invalid", report, feedback, outcome.model(), round + 1, history));
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = new ArrayList<>((List<Map<String, Object>>) request.get("messages"));
        messages.add(Map.of("role", "assistant", "content", outcome.text() == null ? "" : outcome.text()));
        messages.add(Map.of("role", "user", "content", feedback + "\nFix it and return ONLY the complete JSON."));
        Map<String, Object> retry = new LinkedHashMap<>(request);
        retry.put("messages", messages);
        return attempt(tenant, caller, retry, language, round + 1, history);
    }

    @SuppressWarnings("unchecked")
    static boolean isValid(Map<String, Object> report) {
        Object valid = report.get("valid");
        if (valid instanceof Boolean b) {
            return b;
        }
        Object errors = report.get("errors");
        return errors instanceof List<?> l ? l.isEmpty() : errors == null;
    }

    /** The first JSON object of the response (Markdown block or text around it tolerated), with no cleartext S3 key. */
    @SuppressWarnings("unchecked")
    Map<String, Object> parseDag(String text) {
        String candidate = stripFences(text);
        int start = candidate.indexOf('{');
        int end = candidate.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw AiException.badRequest("PIPELINE_INVALID", "the model did not return a JSON object");
        }
        Map<String, Object> dag;
        try {
            dag = this.json.readValue(candidate.substring(start, end + 1), LinkedHashMap.class);
        } catch (RuntimeException e) {
            throw AiException.badRequest("PIPELINE_INVALID", "the model returned unreadable JSON: " + e.getMessage());
        }
        if (!(dag.get("id") instanceof String id) || id.isBlank()) {
            dag.put("id", "generated-pipeline");
        }
        sanitize(dag);
        return dag;
    }

    /** Replaces every S3 credential value with its reference: a DAG never carries a cleartext key (debt 33). */
    @SuppressWarnings("unchecked")
    static void sanitize(Object node) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> m = (Map<String, Object>) map;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (S3_KEYS.matcher(e.getKey()).matches() && !(e.getValue() instanceof Map) && !(e.getValue() instanceof List)) {
                    e.setValue(switch (e.getKey().toLowerCase(Locale.ROOT)) {
                        case "access_key" -> "${AWS_ACCESS_KEY_ID}";
                        case "secret_key" -> "${AWS_SECRET_ACCESS_KEY}";
                        case "session_token" -> "${AWS_SESSION_TOKEN}";
                        default -> "${AWS_ENDPOINT_URL}";
                    });
                } else {
                    sanitize(e.getValue());
                }
            }
        } else if (node instanceof List<?> list) {
            list.forEach(AssistantManager::sanitize);
        }
    }

    /** Identifiers present and unique, types named, dependencies known, no cycle. */
    @SuppressWarnings("unchecked")
    static List<String> structuralProblems(Map<String, Object> dag) {
        List<String> problems = new ArrayList<>();
        if (!(dag.get("tasks") instanceof List<?> tasks) || tasks.isEmpty()) {
            problems.add("tasks must be a non-empty array");
            return problems;
        }
        Map<String, List<String>> deps = new LinkedHashMap<>();
        for (Object raw : tasks) {
            if (!(raw instanceof Map<?, ?> task)) {
                problems.add("every task must be an object");
                continue;
            }
            Object id = task.get("id");
            if (!(id instanceof String s) || s.isBlank()) {
                problems.add("a task has no id");
                continue;
            }
            if (deps.containsKey(s)) {
                problems.add("duplicate task id " + s);
            }
            if (!(task.get("type") instanceof String type) || type.isBlank()) {
                problems.add("task " + s + " has no type");
            }
            List<String> d = new ArrayList<>();
            if (task.get("dependency") instanceof List<?> list) {
                list.forEach(x -> d.add(String.valueOf(x)));
            } else if (task.get("dependency") != null) {
                problems.add("dependency of task " + s + " must be an array");
            }
            deps.put(s, d);
        }
        deps.forEach((id, d) -> d.stream().filter(x -> !deps.containsKey(x)).forEach(x -> problems.add("task " + id + " depends on unknown task " + x)));
        Set<String> done = new HashSet<>();
        for (String id : deps.keySet()) {
            if (cycle(id, deps, new LinkedHashSet<>(), done)) {
                problems.add("the tasks form a cycle through " + id);
                break;
            }
        }
        return problems;
    }

    private static boolean cycle(String id, Map<String, List<String>> deps, Set<String> path, Set<String> done) {
        if (done.contains(id)) {
            return false;
        }
        if (!path.add(id)) {
            return true;
        }
        for (String next : deps.getOrDefault(id, List.of())) {
            if (deps.containsKey(next) && cycle(next, deps, path, done)) {
                return true;
            }
        }
        path.remove(id);
        done.add(id);
        return false;
    }

    // --- F5.6: dataset documentation --------------------------------------------------------------

    @Override
    public Mono<TableDescription> describeTable(Tenant tenant, Map<String, Object> body) {
        return this.gateway.caller(tenant, project(body)).flatMap(caller -> {
            String layer = LlmAdminManager.requiredText(body, "layer_id", 255);
            String database = LlmAdminManager.requiredText(body, "database_id", 255);
            String table = LlmAdminManager.requiredText(body, "table", 255);
            String warehouse = LlmAdminManager.optionalText(body, "datawarehouse_id", 255);
            String sampleQuery = LlmAdminManager.optionalText(body, "sample_query", 8_000);
            Integer rows = LlmAdminManager.optionalInt(body, "sample_rows", 1, 200);
            boolean apply = LlmAdminManager.bool(body, "apply", false);
            String model = LlmAdminManager.optionalText(body, "model", 128);
            return this.catalog.table(tenant, layer, database, table).flatMap(info -> {
                String sql = sampleQuery != null ? sampleQuery
                        : "select * from " + quote(info.databaseName()) + "." + quote(StringUtils.defaultIfBlank(info.technicalName(), info.name()))
                        + " limit " + (rows == null ? 50 : rows);
                return this.data.query(tenant, warehouse, sql, rows == null ? 50 : rows)
                        .map(result -> new Object[]{result, null})
                        .onErrorResume(e -> Mono.just(new Object[]{null, e.getMessage()}))
                        .flatMap(pair -> {
                            DataQueryAdapter.Result sample = (DataQueryAdapter.Result) pair[0];
                            List<Map<String, Object>> profile = sample == null ? List.of() : profile(sample);
                            String prompt = describePrompt(info, sample, profile);
                            Map<String, Object> request = request(model, 0.2, 700,
                                    "You document datasets for a catalog, factually, in the language of the existing descriptions (English if there are none): one paragraph "
                                            + "on what the table contains and its grain, then one line per column. Invent nothing that "
                                            + "the schema or the sample do not show.", prompt);
                            return this.gateway.complete(caller, request, "assist.describe").flatMap(outcome -> {
                                String text = outcome.text() == null ? "" : outcome.text().strip();
                                TableDescription out = new TableDescription(info.tableId(), info.name(), text, profile,
                                        sample == null ? 0 : sample.rows().size(), (String) pair[1], outcome.model(), apply ? "applied" : "generated");
                                if (!apply) {
                                    return Mono.just(out);
                                }
                                Map<String, Object> marker = new LinkedHashMap<>();
                                marker.put(GENERATED_FLAG, "generated");
                                marker.put(GENERATED_FLAG + ".model", outcome.model());
                                marker.put(GENERATED_FLAG + ".at", this.clock.instant().toString());
                                return this.catalog.describe(tenant, layer, database, table, text, marker).thenReturn(out);
                            });
                        });
            });
        });
    }

    static String quote(String identifier) {
        return "\"" + String.valueOf(identifier).replace("\"", "\"\"") + "\"";
    }

    /** Per column: type, null values, distinct values, min and max (text), on the sample. */
    static List<Map<String, Object>> profile(DataQueryAdapter.Result sample) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int c = 0; c < sample.columns().size(); c++) {
            int nulls = 0;
            Set<String> distinct = new HashSet<>();
            String min = null;
            String max = null;
            for (List<Object> row : sample.rows()) {
                Object v = c < row.size() ? row.get(c) : null;
                if (v == null) {
                    nulls++;
                    continue;
                }
                String s = String.valueOf(v);
                distinct.add(s);
                if (min == null || compare(s, min) < 0) {
                    min = s;
                }
                if (max == null || compare(s, max) > 0) {
                    max = s;
                }
            }
            Map<String, Object> column = new LinkedHashMap<>();
            column.put("name", sample.columns().get(c));
            column.put("type", c < sample.types().size() ? sample.types().get(c) : null);
            column.put("nulls", nulls);
            column.put("distinct", distinct.size());
            column.put("min", StringUtils.abbreviate(min, 80));
            column.put("max", StringUtils.abbreviate(max, 80));
            out.add(column);
        }
        return out;
    }

    static int compare(String a, String b) {
        try {
            return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    static String describePrompt(CatalogAdapter.TableInfo info, DataQueryAdapter.Result sample, List<Map<String, Object>> profile) {
        StringBuilder p = new StringBuilder("Table '").append(info.name()).append("' (base ").append(info.databaseName()).append(")\n");
        if (StringUtils.isNotBlank(info.description())) {
            p.append("Current description: ").append(info.description()).append('\n');
        }
        p.append("Catalog columns:\n");
        for (CatalogAdapter.FieldInfo f : info.fields()) {
            p.append("- ").append(f.name()).append(" (").append(f.type()).append(")");
            if (StringUtils.isNotBlank(f.description())) {
                p.append(": ").append(f.description());
            }
            p.append('\n');
        }
        if (sample != null) {
            p.append("Sample profile (").append(sample.rows().size()).append(" rows):\n");
            for (Map<String, Object> column : profile) {
                p.append("- ").append(column.get("name")).append(": ").append(column.get("nulls")).append(" nulls, ")
                        .append(column.get("distinct")).append(" distinct, from ").append(column.get("min")).append(" to ").append(column.get("max")).append('\n');
            }
            p.append("First rows:\n");
            for (List<Object> row : sample.rows().subList(0, Math.min(5, sample.rows().size()))) {
                p.append(StringUtils.abbreviate(String.valueOf(row), 400)).append('\n');
            }
        }
        return p.toString();
    }
}
