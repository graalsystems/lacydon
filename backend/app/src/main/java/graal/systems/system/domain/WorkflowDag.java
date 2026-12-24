// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.AgentTask;
import graal.systems.system.ApprovalTask;
import graal.systems.system.CatalogTask;
import graal.systems.system.ConditionTask;
import graal.systems.system.HttpTask;
import graal.systems.system.InferenceTask;
import graal.systems.system.WaitTask;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.EndTask;
import graal.systems.system.ErrorTask;
import graal.systems.system.JobTask;
import graal.systems.system.ScriptTask;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.StartTask;
import graal.systems.system.Task;
import graal.systems.system.TimeTask;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowTask;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The graph of a workflow, executed INSIDE graal-api (R2.3, ADR 0018) instead of an Argo CR.
 *
 * <p>A step starts when ALL its {@code depends} have finished without failure (succeeded or
 * skipped). The admitted types, and what the engine ({@code WorkflowEngine}) does with them:
 * <ul>
 *   <li>{@link JobTask}: an ordinary run of job {@code ref}; with {@code success_condition} (2026-11-05, also
 *     for
 *   a {@link ScriptTask}), the attempt only succeeds if the expression holds on the results of ITS run
 *   ({@code results.<key>}, alias {@code outputs}) — {@link #successCondition};</li>
 *   <li>{@link ScriptTask} (2026-10-19): a run of a {@code bash} job MANAGED by graal ({@code system}
 *   scope, invisible in lists), hence the same guarantees as a bash job: restricted PSA pod,
 *   the run's NetworkPolicy, image {@code graal.runtime.images.bash}, no identity or secret;</li>
 *   <li>{@link WorkflowTask} (2026-10-19): a run of workflow {@code ref} (same project), awaited
 *   until its end; never a cycle, at most {@link #MAX_NESTING} levels;</li>
 *   <li>{@link TimeTask} (2026-10-19): a wait, without a pod;</li>
 *   <li>{@link ConditionTask} (2026-10-19): {@link WorkflowCondition} on the upstream steps; false,
 *   it is skipped with everything that depends on it;</li>
 *   <li>{@link ErrorTask} (2026-10-19): makes the run fail with its {@code message};</li>
 *   <li>{@link StartTask} / {@link EndTask}: milestones.</li>
 * </ul>
 *
 * <p><b>Skips.</b> A step is SKIPPED if one of its dependencies is a skipped {@link ConditionTask}
 * (false, or itself skipped), or if ALL its dependencies are skipped. A join
 * ({@code end} after two branches of which only one ran) therefore starts normally.
 *
 * <p><b>Permissions.</b> Every type that LAUNCHES something ({@link JobTask}, {@link ScriptTask},
 * {@link WorkflowTask}) is checked by {@code WorkflowManager#checkTasks} on write AND at
 * launch, under the caller's authorization; the engine, which launches as system, checks the project again
 * before each step. This is the flaw fixed on 2026-10-01 for jobs: do not admit a new
 * launching type without this check.
 */
public final class WorkflowDag {

    /** Ceiling on the retries of a step (F3.9, 2026-10-10): at most 11 attempts. */
    public static final int MAX_RETRIES = 10;
    /** Default delay before a retry, in seconds. */
    public static final int DEFAULT_RETRY_DELAY_SECONDS = 10;
    /** Ceiling on the delay before a retry: one day. */
    public static final int MAX_RETRY_DELAY_SECONDS = 86_400;
    /** Ceiling on a {@link TimeTask#getDurationSeconds()} wait: seven days (the run's timeout applies too). */
    public static final int MAX_WAIT_SECONDS = 7 * 86_400;
    /** Ceiling on the size of a script, in characters. */
    public static final int MAX_SCRIPT_LENGTH = 65_536;
    /** Ceiling on a step's timeout ({@code timeout_seconds}, lot L2, 2026-10-21): one day. */
    public static final int MAX_TIMEOUT_SECONDS = 86_400;
    /** Ceiling on the number of parameters of a run, or of a step (lot L2, 2026-10-21). */
    public static final int MAX_PARAMETERS = 64;
    /** Ceiling on the size of the parameters serialized as JSON ({@code GRAAL_WORKFLOW_PARAMETERS}), in characters. */
    public static final int MAX_PARAMETERS_JSON = 8_192;
    private static final java.util.regex.Pattern PARAMETER_NAME = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");
    /** Ceiling on the size of parameter values, in characters. */
    public static final int MAX_PARAMETER_VALUE = 1_024;
    /** Ceiling on the nesting of sub-workflows: one workflow, and at most 5 levels below it. */
    public static final int MAX_NESTING = 5;
    /** ADR 0102 : at most this many items in a {@code for_each}. */
    public static final int MAX_ITEMS = 1_000;
    /** ADR 0102 : items of a {@code for_each} in flight by default, and at most. */
    public static final int DEFAULT_MAX_PARALLEL = 4;
    public static final int MAX_PARALLEL = 64;
    /** ADR 0102 : ceiling of {@code max_parallel_tasks}. */
    public static final int MAX_PARALLEL_TASKS = 256;
    /** ADR 0102 : a sensor or an approval may wait up to seven days. */
    public static final int MAX_WAIT_TIMEOUT_SECONDS = 7 * 86_400;
    /** ADR 0102 : default timeout of one call of an http, agent, inference or catalog step. */
    public static final int DEFAULT_CALL_TIMEOUT_SECONDS = 300;
    private static final java.util.regex.Pattern LOCK_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Set<String> HTTP_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD");
    private static final Set<String> FORBIDDEN_HEADERS = Set.of("authorization", "cookie", "host", "content-length", "transfer-encoding");
    private static final Set<String> ENTITY_TYPES = Set.of("table", "topic", "dashboard", "pipeline", "mlmodel", "container");
    private static final Set<String> CATALOG_ACTIONS = Set.of("run_ingestion", "get_entity", "check_quality", "add_lineage");

    /**
     * A step's trigger rule (lot L2, 2026-10-21), in Airflow's sense:
     * <ul>
     *   <li>{@link #ALL_SUCCESS} (default): starts if all its dependencies succeeded or were skipped;
     *   if one FAILED, it is skipped;</li>
     *   <li>{@link #ALL_DONE}: starts as soon as all its dependencies have finished, succeeded, skipped OR
     *   failed (reapplying permissions, cleaning up); never skipped;</li>
     *   <li>{@link #ONE_FAILED}: starts when all its dependencies have finished AND at least one
     *   failed (compensation); otherwise it is skipped.</li>
     * </ul>
     * The run stays failed if a step failed for good, even if an {@code all_done} step succeeded
     * afterwards.
     */
    public enum TriggerRule {
        ALL_SUCCESS("all_success"), ALL_DONE("all_done"), ONE_FAILED("one_failed");

        private final String value;

        TriggerRule(String value) {
            this.value = value;
        }

        public String value() {
            return this.value;
        }

        /** The rule of this name ({@code null} or empty = the default), or {@code null} if it is unknown. */
        static TriggerRule parse(String value) {
            if (value == null || value.isBlank()) {
                return ALL_SUCCESS;
            }
            for (TriggerRule rule : values()) {
                if (rule.value.equals(value)) {
                    return rule;
                }
            }
            return null;
        }
    }

    private final Map<String, Task> tasks;
    private final Map<String, WorkflowCondition> conditions;

    private WorkflowDag(Map<String, Task> tasks, Map<String, WorkflowCondition> conditions) {
        this.tasks = tasks;
        this.conditions = conditions;
    }

    /** Validates the workflow and returns its graph: unique names, known dependencies, no cycle. */
    public static WorkflowDag of(Workflow workflow) {
        List<Task> list = workflow.getTasks() == null ? List.of() : workflow.getTasks();
        if (list.isEmpty()) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("no step");
        }
        Map<String, Task> tasks = new LinkedHashMap<>();
        for (Task task : list) {
            if (task == null) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("empty step");
            }
            checkOwnFields(task, workflow.getId());
            if (task.getRetries() != null && (task.getRetries() < 0 || task.getRetries() > MAX_RETRIES)) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': retries between 0 and " + MAX_RETRIES);
            }
            if (task.getRetryDelaySeconds() != null && (task.getRetryDelaySeconds() < 0 || task.getRetryDelaySeconds() > MAX_RETRY_DELAY_SECONDS)) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': retry_delay_seconds between 0 and " + MAX_RETRY_DELAY_SECONDS);
            }
            checkSemantics(task);
            if (StringUtils.isBlank(task.getName()) || tasks.putIfAbsent(task.getName(), task) != null) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("empty or duplicate step name: " + task.getName());
            }
        }
        for (Task task : tasks.values()) {
            for (String dependency : dependsOf(task)) {
                if (!tasks.containsKey(dependency)) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("'" + task.getName() + "' depends on '" + dependency + "', which is unknown");
                }
            }
        }
        for (String name : tasks.keySet()) {
            String base = WorkflowRunStep.baseName(name);
            if (!base.equals(name) && tasks.containsKey(base) && tasks.get(base).getForEach() != null) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step name '" + name + "' reserved for the items of '" + base + "'");
            }
        }
        WorkflowDag dag = new WorkflowDag(tasks, new HashMap<>());
        dag.checkAcyclic();
        dag.checkConditions();
        dag.checkTemplates();
        return dag;
    }

    /**
     * Lot L2 (2026-10-21): the bounds of a step's semantics (timeout, trigger rule, default
     * parameters). Shared between {@link #of} (at launch) and {@link #checkWritable} (when the workflow is written).
     */
    private static void checkSemantics(Task task) {
        int maxTimeout = task instanceof WaitTask || task instanceof ApprovalTask ? MAX_WAIT_TIMEOUT_SECONDS : MAX_TIMEOUT_SECONDS;
        if (task.getTimeoutSeconds() != null && (task.getTimeoutSeconds() < 1 || task.getTimeoutSeconds() > maxTimeout)) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': timeout_seconds between 1 and " + maxTimeout);
        }
        checkFanOutAndTarget(task);
        if (task instanceof AgentTask agent) {
            // ADR 0102 §7: refused from the write on (creation, PATCH, apply), not only at launch.
            checkAgentProvider(agent);
        }
        if (TriggerRule.parse(task.getTriggerRule()) == null) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': trigger_rule '" + task.getTriggerRule()
                    + "' unknown (all_success, all_done or one_failed)");
        }
        List<String> stepParameters = stepParameters(task);
        if (stepParameters != null) {
            try {
                parametersJson(parameters(stepParameters));
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': parameters, " + e.getMessage());
            }
        }
        String successCondition = successCondition(task);
        if (successCondition != null) {
            WorkflowCondition parsed;
            try {
                parsed = WorkflowCondition.parse(successCondition);
            } catch (IllegalArgumentException e) {
                throw invalid(task, "success_condition invalid, " + e.getMessage());
            }
            // The cited (upstream) steps can only be checked with the graph, in checkTemplates.
            checkCited(task, "success_condition", Set.of(), parsed.roots(), Set.of(), WorkflowCondition.OWN_RESULTS);
        }
    }

    /**
     * The success condition of a job or script step (2026-11-05), or null: it reads the results of the run of the
     * step
     * ITSELF ({@code results.<key>}, alias {@code outputs}), in addition to the roots of any expression.
     */
    public static String successCondition(Task task) {
        return switch (task) {
            case JobTask job -> job.getSuccessCondition();
            case ScriptTask script -> script.getSuccessCondition();
            default -> null;
        };
    }

    /** On WRITING a workflow: {@code max_active_runs} ≥ 1 and the semantics of each step (400 {@code WORKFLOW_INVALID}). */
    public static void checkWritable(Workflow workflow) {
        if (workflow.getMaxActiveRuns() != null && workflow.getMaxActiveRuns() < 1) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("max_active_runs must be at least 1");
        }
        if (workflow.getFailurePolicy() != null && !graal.systems.system.Workflow.FAILURE_POLICY_STOP.equals(workflow.getFailurePolicy())
                && !graal.systems.system.Workflow.FAILURE_POLICY_DOWNSTREAM.equals(workflow.getFailurePolicy())) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("failure_policy: stop or downstream");
        }
        if (workflow.getMaxParallelTasks() != null && (workflow.getMaxParallelTasks() < 1 || workflow.getMaxParallelTasks() > MAX_PARALLEL_TASKS)) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("max_parallel_tasks between 1 and " + MAX_PARALLEL_TASKS);
        }
        // Decision of 2026-11-05: a cron launches its runs on its own; without a target, every due time ended in 400.
        if (workflow.getSchedule() instanceof graal.systems.system.CronSchedule cron
                && StringUtils.isBlank(cron.getInfrastructureId()) && StringUtils.isBlank(cron.getDeviceId())) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                    "schedule: a cron-scheduled workflow names its infrastructure_id (or its device_id), where its runs will run");
        }
        try {
            WorkflowInputs.check(workflow.getInputs());
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("inputs: " + e.getMessage());
        }
        if (workflow.getTasks() != null) {
            for (Task task : workflow.getTasks()) {
                if (task != null) {
                    checkSemantics(task);
                }
            }
        }
    }


    private static RuntimeException invalid(Task task, String why) {
        return StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': " + why);
    }

    private static void oneOf(Task task, String field, String value, Set<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw invalid(task, "unknown " + field + " '" + value + "' (" + String.join(", ", new java.util.TreeSet<>(allowed)) + ")");
        }
    }

    private static void required(Task task, String field, String value) {
        if (StringUtils.isBlank(value)) {
            throw invalid(task, field + " is required");
        }
    }

    private static void bounded(Task task, String field, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            throw invalid(task, field + " between " + min + " and " + max);
        }
    }

    /** The step parameters ({@code name=value}) of a job, script or sub-workflow step, or null. */
    public static List<String> stepParameters(Task task) {
        return switch (task) {
            case JobTask job -> job.getParameters();
            case ScriptTask script -> script.getParameters();
            case WorkflowTask sub -> sub.getParameters();
            default -> null;
        };
    }

    /** ADR 0102 : for_each, max_parallel, lock, target of a step. */
    private static void checkFanOutAndTarget(Task task) {
        if (task.getForEach() != null) {
            if (task instanceof StartTask || task instanceof EndTask || task instanceof ConditionTask || task instanceof ErrorTask
                    || task instanceof ApprovalTask) {
                throw invalid(task, "for_each is not allowed on this type of step");
            }
            if (task.getForEach().isBlank() || task.getForEach().length() > 4096) {
                throw invalid(task, "for_each empty or longer than 4096 characters");
            }
            String text = task.getForEach().strip();
            if (!WorkflowTemplate.isTemplate(text)) {
                Object literal = literalArray(text);
                if (!(literal instanceof List<?> list) || list.size() > MAX_ITEMS) {
                    throw invalid(task, "for_each must be a {{ … }} template or a JSON array of at most " + MAX_ITEMS + " items");
                }
            }
        }
        bounded(task, "max_parallel", task.getMaxParallel(), 1, MAX_PARALLEL);
        if (task.getLock() != null && !LOCK_NAME.matcher(task.getLock()).matches()) {
            throw invalid(task, "lock '" + task.getLock() + "' invalid ([A-Za-z0-9_.:-], at most 128 characters)");
        }
        boolean infrastructure = StringUtils.isNotBlank(task.getInfrastructureId());
        boolean device = StringUtils.isNotBlank(task.getDeviceId());
        if (infrastructure || device) {
            if (!(task instanceof JobTask || task instanceof ScriptTask)) {
                throw invalid(task, "infrastructure_id and device_id only apply to a job or script step");
            }
            if (infrastructure && device) {
                throw invalid(task, "at most one of infrastructure_id and device_id");
            }
        }
    }

    /** A JSON array literal, or null when unreadable. */
    public static Object literalArray(String text) {
        try {
            return tools.jackson.databind.json.JsonMapper.builder().build().readValue(text, Object.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void checkExpression(Task task, String field, String expression) {
        if (expression == null) {
            return;
        }
        try {
            WorkflowCondition.parse(expression);
        } catch (IllegalArgumentException e) {
            throw invalid(task, field + " invalid, " + e.getMessage());
        }
    }

    private static void checkHttp(HttpTask http) {
        boolean connection = StringUtils.isNotBlank(http.getConnectionId());
        boolean url = StringUtils.isNotBlank(http.getUrl());
        if (connection == url) {
            throw invalid(http, "exactly one of connection_id and url");
        }
        if (url && !(http.getUrl().startsWith("https://") || http.getUrl().startsWith("http://"))) {
            throw invalid(http, "url must start with http:// or https://");
        }
        oneOf(http, "method", http.getMethod(), HTTP_METHODS);
        if (http.getHeaders() != null) {
            for (String header : http.getHeaders().keySet()) {
                String lower = header == null ? "" : header.toLowerCase(java.util.Locale.ROOT);
                if (FORBIDDEN_HEADERS.contains(lower) || lower.startsWith("proxy-") || lower.isBlank()) {
                    throw invalid(http, "header '" + header + "' refused (the credentials come from the connection)");
                }
            }
        }
        if (http.getBody() != null && http.getBody().length() > 65_536) {
            throw invalid(http, "body longer than 65536 characters");
        }
        if (http.getExpectedStatus() != null) {
            for (Integer status : http.getExpectedStatus()) {
                if (status == null || status < 100 || status > 599) {
                    throw invalid(http, "expected_status between 100 and 599");
                }
            }
        }
        checkExpression(http, "success_condition", http.getSuccessCondition());
    }

    /**
     * ADR 0102 §7 (2026-11-12): the providers of the {@code agent} step are {@link AgentTask#PROVIDERS}, public
     * protocols. Another one — a removed provider, read in a workflow written before — is refused on write
     * ({@link #checkWritable}) as at launch ({@link #of}): 400 {@code WORKFLOW_INVALID} naming it, never a
     * redirection to {@code llm}.
     */
    private static void checkAgentProvider(AgentTask agent) {
        oneOf(agent, "provider", agent.getProvider() == null ? AgentTask.LLM : agent.getProvider(), AgentTask.PROVIDERS);
    }

    private static void checkAgent(AgentTask agent) {
        String provider = agent.getProvider() == null ? AgentTask.LLM : agent.getProvider();
        checkAgentProvider(agent);
        required(agent, "prompt", agent.getPrompt());
        if (agent.getPrompt().length() > 32_768 || (agent.getSystem() != null && agent.getSystem().length() > 32_768)) {
            throw invalid(agent, "prompt or system longer than 32768 characters");
        }
        oneOf(agent, "output_format", agent.getOutputFormat(), Set.of("text", "json"));
        if (agent.getTemperature() != null && (agent.getTemperature() < 0 || agent.getTemperature() > 2)) {
            throw invalid(agent, "temperature between 0 and 2");
        }
        bounded(agent, "max_tokens", agent.getMaxTokens(), 1, 32_768);
        bounded(agent, "poll_interval_seconds", agent.getPollIntervalSeconds(), 5, 3600);
        if (!AgentTask.LLM.equals(provider)) {
            required(agent, "connection_id", agent.getConnectionId());
        }
    }

    private static void checkInference(InferenceTask inference) {
        required(inference, "provider", inference.getProvider());
        oneOf(inference, "provider", inference.getProvider(),
                Set.of(InferenceTask.ENDPOINT, InferenceTask.LLM, InferenceTask.OPENAI, InferenceTask.KSERVE_V2));
        oneOf(inference, "operation", inference.getOperation(), Set.of("chat", "embeddings", "completions"));
        switch (inference.getProvider()) {
            case InferenceTask.ENDPOINT -> {
                required(inference, "endpoint_id", inference.getEndpointId());
                required(inference, "input", inference.getInput());
            }
            case InferenceTask.KSERVE_V2 -> {
                required(inference, "connection_id", inference.getConnectionId());
                required(inference, "model", inference.getModel());
                required(inference, "input", inference.getInput());
            }
            default -> {
                if (InferenceTask.OPENAI.equals(inference.getProvider())) {
                    required(inference, "connection_id", inference.getConnectionId());
                    required(inference, "model", inference.getModel());
                }
                if (StringUtils.isBlank(inference.getPrompt()) && StringUtils.isBlank(inference.getInput())) {
                    throw invalid(inference, "prompt or input is required");
                }
            }
        }
        if (inference.getInput() != null && inference.getInput().length() > 1_048_576) {
            throw invalid(inference, "input larger than 1 MiB");
        }
    }

    private static void checkCatalog(CatalogTask catalog) {
        oneOf(catalog, "provider", catalog.getProvider(), Set.of(CatalogTask.OPENMETADATA));
        required(catalog, "connection_id", catalog.getConnectionId());
        required(catalog, "action", catalog.getAction());
        oneOf(catalog, "action", catalog.getAction(), CATALOG_ACTIONS);
        oneOf(catalog, "entity_type", catalog.getEntityType(), ENTITY_TYPES);
        bounded(catalog, "max_failures", catalog.getMaxFailures(), 0, Integer.MAX_VALUE);
        bounded(catalog, "poll_interval_seconds", catalog.getPollIntervalSeconds(), 5, 3600);
        if ("run_ingestion".equals(catalog.getAction())) {
            required(catalog, "pipeline", catalog.getPipeline());
        } else {
            required(catalog, "entity", catalog.getEntity());
        }
        if ("add_lineage".equals(catalog.getAction()) && (catalog.getUpstream() == null || catalog.getUpstream().isEmpty()
                || catalog.getUpstream().size() > 64)) {
            throw invalid(catalog, "upstream: 1 to 64 entities");
        }
    }

    private static void checkWait(WaitTask wait) {
        required(wait, "sensor", wait.getSensor());
        oneOf(wait, "sensor", wait.getSensor(), Set.of(WaitTask.HTTP, WaitTask.OBJECT, WaitTask.RUN));
        bounded(wait, "poke_interval_seconds", wait.getPokeIntervalSeconds(), 10, 3600);
        bounded(wait, "min_count", wait.getMinCount(), 1, 1000);
        switch (wait.getSensor()) {
            case WaitTask.HTTP -> {
                if (StringUtils.isNotBlank(wait.getConnectionId()) == StringUtils.isNotBlank(wait.getUrl())) {
                    throw invalid(wait, "exactly one of connection_id and url");
                }
                checkExpression(wait, "condition", wait.getCondition());
            }
            case WaitTask.OBJECT -> {
                required(wait, "bucket_id", wait.getBucketId());
                required(wait, "prefix", wait.getPrefix());
            }
            default -> {
                if (StringUtils.isNotBlank(wait.getJobId()) == StringUtils.isNotBlank(wait.getWorkflowId())) {
                    throw invalid(wait, "exactly one of job_id and workflow_id");
                }
                String since = wait.getSince();
                if (since != null && !since.equals("run_start") && !since.equals("logical_date")) {
                    try {
                        java.time.Duration.parse(since);
                    } catch (java.time.format.DateTimeParseException e) {
                        throw invalid(wait, "since: run_start, logical_date or an ISO-8601 duration (P1D)");
                    }
                }
            }
        }
    }

    /**
     * The templates of a step, by field (ADR 0102). Only these fields are rendered ; a {@code {{} elsewhere is
     * text.
     */
    public static Map<String, String> templates(Task task) {
        Map<String, String> out = new LinkedHashMap<>();
        java.util.function.BiConsumer<String, String> put = (field, value) -> {
            if (value != null) {
                out.put(field, value);
            }
        };
        put.accept("for_each", task.getForEach());
        List<String> stepParameters = stepParameters(task);
        if (stepParameters != null) {
            for (int i = 0; i < stepParameters.size(); i++) {
                put.accept("parameters[" + i + "]", stepParameters.get(i));
            }
        }
        switch (task) {
            case HttpTask http -> {
                put.accept("url", http.getUrl());
                put.accept("path", http.getPath());
                put.accept("body", http.getBody());
                if (http.getQuery() != null) {
                    http.getQuery().forEach((k, v) -> put.accept("query." + k, v));
                }
                if (http.getHeaders() != null) {
                    http.getHeaders().forEach((k, v) -> put.accept("headers." + k, v));
                }
            }
            case AgentTask agent -> {
                put.accept("prompt", agent.getPrompt());
                put.accept("system", agent.getSystem());
            }
            case InferenceTask inference -> {
                put.accept("prompt", inference.getPrompt());
                put.accept("input", inference.getInput());
            }
            case CatalogTask catalog -> {
                put.accept("pipeline", catalog.getPipeline());
                put.accept("entity", catalog.getEntity());
                if (catalog.getUpstream() != null) {
                    for (int i = 0; i < catalog.getUpstream().size(); i++) {
                        put.accept("upstream[" + i + "]", catalog.getUpstream().get(i));
                    }
                }
            }
            case WaitTask wait -> {
                put.accept("url", wait.getUrl());
                put.accept("path", wait.getPath());
                put.accept("prefix", wait.getPrefix());
            }
            case ApprovalTask approval -> put.accept("message", approval.getMessage());
            default -> {
            }
        }
        return out;
    }

    /** The expressions of a step besides a condition : read the {@code response} of an HTTP call. */
    public static Map<String, String> responseExpressions(Task task) {
        Map<String, String> out = new LinkedHashMap<>();
        if (task instanceof HttpTask http && http.getSuccessCondition() != null) {
            out.put("success_condition", http.getSuccessCondition());
        }
        if (task instanceof WaitTask wait && wait.getCondition() != null) {
            out.put("condition", wait.getCondition());
        }
        return out;
    }

    /** Every template and expression of every step parses and cites only upstream steps (ADR 0102). */
    private void checkTemplates() {
        for (Task task : this.tasks.values()) {
            Set<String> ancestors = null;
            for (Map.Entry<String, String> field : templates(task).entrySet()) {
                if (!WorkflowTemplate.isTemplate(field.getValue())) {
                    continue;
                }
                WorkflowTemplate template;
                try {
                    template = WorkflowTemplate.parse(field.getValue());
                } catch (IllegalArgumentException e) {
                    throw invalid(task, field.getKey() + ": invalid template, " + e.getMessage());
                }
                ancestors = ancestors == null ? ancestors(task.getName()) : ancestors;
                checkCited(task, field.getKey(), template.references(), template.roots(), ancestors, Set.of());
            }
            for (Map.Entry<String, String> field : responseExpressions(task).entrySet()) {
                WorkflowCondition parsed = WorkflowCondition.parse(field.getValue());
                ancestors = ancestors == null ? ancestors(task.getName()) : ancestors;
                checkCited(task, field.getKey(), parsed.references(), parsed.roots(), ancestors, Set.of("response"));
            }
            String successCondition = successCondition(task);
            if (successCondition != null) {
                WorkflowCondition parsed = WorkflowCondition.parse(successCondition);
                ancestors = ancestors == null ? ancestors(task.getName()) : ancestors;
                checkCited(task, "success_condition", parsed.references(), parsed.roots(), ancestors, WorkflowCondition.OWN_RESULTS);
            }
            if (task instanceof ConditionTask) {
                WorkflowCondition parsed = this.conditions.get(task.getName());
                if (parsed != null) {
                    checkCited(task, "expression", Set.of(), parsed.roots(), Set.of(), Set.of());
                }
            }
        }
    }

    /**
     * The cited steps are upstream; {@code item} is only read under for_each; the roots specific to a field
     * ({@code response} of a call, {@code results}/{@code outputs} of a run) are only read where they exist
     * ({@code own}).
     */
    private static void checkCited(Task task, String field, Set<String> steps, Set<String> roots, Set<String> ancestors,
                                   Set<String> own) {
        for (String cited : steps) {
            if (!ancestors.contains(cited)) {
                throw invalid(task, field + " cites '" + cited + "', which is not upstream of the step");
            }
        }
        if ((roots.contains("item") || roots.contains("item_index")) && task.getForEach() == null) {
            throw invalid(task, field + " reads item, which only exists in a for_each step");
        }
        if (roots.contains("response") && !own.contains("response")) {
            throw invalid(task, field + " reads response, which only exists in success_condition (http) and condition (wait)");
        }
        for (String root : WorkflowCondition.OWN_RESULTS) {
            if (roots.contains(root) && !own.contains(root)) {
                throw invalid(task, field + " reads " + root + ", which only exists in success_condition (job, script);"
                        + " elsewhere, steps.<name>.outputs");
            }
        }
    }

    /** The steps by depth (ADR 0102) : the steps of a level only depend on earlier levels. */
    public List<List<String>> levels() {
        Map<String, Integer> depth = new LinkedHashMap<>();
        for (String name : this.tasks.keySet()) {
            depth(name, depth);
        }
        List<List<String>> levels = new ArrayList<>();
        depth.forEach((name, d) -> {
            while (levels.size() <= d) {
                levels.add(new ArrayList<>());
            }
            levels.get(d).add(name);
        });
        return levels;
    }

    private int depth(String name, Map<String, Integer> memo) {
        Integer known = memo.get(name);
        if (known != null) {
            return known;
        }
        int d = 0;
        for (String dependency : dependsOf(this.tasks.get(name))) {
            d = Math.max(d, depth(dependency, memo) + 1);
        }
        memo.put(name, d);
        return d;
    }

    /** ADR 0102 : the steps graal-api executes itself, without a pod. */
    public static boolean external(Task task) {
        return task instanceof HttpTask || task instanceof AgentTask || task instanceof InferenceTask
                || task instanceof CatalogTask || task instanceof WaitTask || task instanceof ApprovalTask;
    }

    /** The fields specific to each type. */
    private static void checkOwnFields(Task task, String workflowId) {
        String name = task.getName();
        switch (task) {
            case JobTask job -> {
                if (StringUtils.isBlank(job.getRef())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "' without a job (ref)");
                }
            }
            case WorkflowTask sub -> {
                if (StringUtils.isBlank(sub.getRef())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "' without a workflow (ref)");
                }
                if (sub.getRef().equals(workflowId)) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "': a workflow does not launch itself");
                }
            }
            case ScriptTask script -> {
                if (StringUtils.isBlank(script.getScript())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "' without a script");
                }
                if (script.getScript().length() > MAX_SCRIPT_LENGTH) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "': script longer than " + MAX_SCRIPT_LENGTH + " characters");
                }
            }
            case TimeTask time -> {
                boolean duration = time.getDurationSeconds() != null;
                boolean until = time.getUntil() != null;
                if (duration == until) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "': exactly one of duration_seconds or until");
                }
                if (duration && (time.getDurationSeconds() < 0 || time.getDurationSeconds() > MAX_WAIT_SECONDS)) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "': duration_seconds between 0 and " + MAX_WAIT_SECONDS);
                }
            }
            case ConditionTask condition -> {
                if (StringUtils.isBlank(condition.getExpression())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "' without an expression");
                }
            }
            case ErrorTask error -> {
                if (error.getMessage() != null && error.getMessage().length() > 4096) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "': message longer than 4096 characters");
                }
            }
            case HttpTask http -> checkHttp(http);
            case AgentTask agent -> checkAgent(agent);
            case InferenceTask inference -> checkInference(inference);
            case CatalogTask catalog -> checkCatalog(catalog);
            case WaitTask wait -> checkWait(wait);
            case ApprovalTask approval -> {
                if (approval.getMessage() != null && approval.getMessage().length() > 4096) {
                    throw invalid(approval, "message longer than 4096 characters");
                }
                if (approval.getApprovers() != null && approval.getApprovers().size() > 64) {
                    throw invalid(approval, "at most 64 approvers");
                }
                oneOf(approval, "on_timeout", approval.getOnTimeout(), Set.of("fail", "approve", "skip"));
            }
            case StartTask start -> {
                // jalon
            }
            case EndTask end -> {
                // jalon
            }
            default -> throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + name + "': unknown type "
                    + task.getClass().getSimpleName());
        }
    }

    public static List<String> dependsOf(Task task) {
        return task.getDepends() == null ? List.of() : task.getDepends();
    }

    private void checkAcyclic() {
        Map<String, Integer> state = new HashMap<>();
        for (String name : this.tasks.keySet()) {
            visit(name, state);
        }
    }

    private void visit(String name, Map<String, Integer> state) {
        Integer s = state.get(name);
        if (Integer.valueOf(2).equals(s)) {
            return;
        }
        if (Integer.valueOf(1).equals(s)) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("dependency cycle going through '" + name + "'");
        }
        state.put(name, 1);
        for (String dependency : dependsOf(this.tasks.get(name))) {
            visit(dependency, state);
        }
        state.put(name, 2);
    }

    /** Each condition is parsed, and only cites steps upstream of it. */
    private void checkConditions() {
        for (Task task : this.tasks.values()) {
            if (task instanceof ConditionTask condition) {
                WorkflowCondition parsed;
                try {
                    parsed = WorkflowCondition.parse(condition.getExpression());
                } catch (IllegalArgumentException e) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': invalid expression, " + e.getMessage());
                }
                Set<String> ancestors = ancestors(task.getName());
                for (String cited : parsed.references()) {
                    if (!ancestors.contains(cited)) {
                        throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("step '" + task.getName() + "': the expression cites '"
                                + cited + "', which is not upstream of the condition");
                    }
                }
                this.conditions.put(task.getName(), parsed);
            }
        }
    }

    /** The steps that {@code name} depends on, directly or not. */
    public Set<String> ancestors(String name) {
        Set<String> seen = new HashSet<>();
        List<String> todo = new ArrayList<>(dependsOf(this.tasks.get(name)));
        while (!todo.isEmpty()) {
            String next = todo.removeLast();
            if (seen.add(next)) {
                todo.addAll(dependsOf(this.tasks.get(next)));
            }
        }
        return seen;
    }

    public Collection<Task> tasks() {
        return this.tasks.values();
    }

    public Task task(String name) {
        return this.tasks.get(name);
    }

    /** The parsed condition of a {@link ConditionTask}. */
    public WorkflowCondition condition(String name) {
        return this.conditions.get(name);
    }

    /** The steps that launch a run (of a job or a workflow): only they are retried. */
    public static boolean launches(Task task) {
        return task instanceof JobTask || task instanceof ScriptTask || task instanceof WorkflowTask;
    }

    /** The task of a step row, an item row {@code name[i]} included. */
    public Task taskOf(String stepName) {
        Task task = this.tasks.get(stepName);
        return task != null ? task : this.tasks.get(WorkflowRunStep.baseName(stepName));
    }

    /** The number of attempts allowed for a step: 1 + its retries (1 for a step that launches nothing). */
    public static int maxAttempts(Task task) {
        boolean call = task instanceof HttpTask || task instanceof AgentTask || task instanceof InferenceTask || task instanceof CatalogTask;
        if (!launches(task) && !call) {
            return 1;
        }
        return 1 + (task.getRetries() == null ? 0 : Math.max(0, Math.min(MAX_RETRIES, task.getRetries())));
    }

    /** The delay before a retry of the step. */
    public static java.time.Duration retryDelay(Task task) {
        int seconds = task.getRetryDelaySeconds() == null ? DEFAULT_RETRY_DELAY_SECONDS
                : Math.max(0, Math.min(MAX_RETRY_DELAY_SECONDS, task.getRetryDelaySeconds()));
        return java.time.Duration.ofSeconds(seconds);
    }

    /** A step's trigger rule (default {@link TriggerRule#ALL_SUCCESS}). */
    public static TriggerRule rule(Task task) {
        TriggerRule rule = TriggerRule.parse(task.getTriggerRule());
        return rule == null ? TriggerRule.ALL_SUCCESS : rule;
    }

    /** True if at least one step departs from the default rule: the engine then does not stop dead on a failure. */
    public boolean usesTriggerRules() {
        return this.tasks.values().stream().anyMatch(task -> rule(task) != TriggerRule.ALL_SUCCESS);
    }

    /**
     * The ready steps: not yet launched, and whose dependencies have all finished without failure
     * ({@code done} = succeeded or skipped).
     */
    public List<Task> ready(Set<String> done, Set<String> started) {
        return ready(done, Set.of(), started);
    }

    /**
     * The ready steps (lot L2, 2026-10-21): not yet launched, and whose dependencies have ALL
     * finished — succeeded or skipped ({@code done}), or failed for good ({@code failed}). Ready does not
     * mean launched: {@link #skipped(Task, Set, Set)} says whether the step's rule ({@link TriggerRule})
     * skips it. Without a failure, this is the previous behavior.
     */
    public List<Task> ready(Set<String> done, Set<String> failed, Set<String> started) {
        List<Task> ready = new ArrayList<>();
        for (Task task : this.tasks.values()) {
            if (started.contains(task.getName())) {
                continue;
            }
            boolean settled = true;
            for (String dependency : dependsOf(task)) {
                settled &= done.contains(dependency) || failed.contains(dependency);
            }
            if (settled) {
                ready.add(task);
            }
        }
        return ready;
    }

    /**
     * True if a ready step must be SKIPPED: one of its dependencies is a skipped condition, or
     * all its dependencies (at least one) are skipped.
     */
    public boolean skipped(Task task, Set<String> skipped) {
        return skipped(task, skipped, Set.of());
    }

    /**
     * True if a ready step must be SKIPPED (lot L2, 2026-10-21), according to its {@link TriggerRule}:
     * <ul>
     *   <li>{@code all_done}: never;</li>
     *   <li>{@code one_failed}: when none of its dependencies failed (nothing to compensate);</li>
     *   <li>{@code all_success}: when a dependency failed, when a dependency is a
     *   skipped {@link ConditionTask}, or when all its dependencies (at least one) are skipped.</li>
     * </ul>
     */
    public boolean skipped(Task task, Set<String> skipped, Set<String> failed) {
        List<String> depends = dependsOf(task);
        switch (rule(task)) {
            case ALL_DONE:
                return false;
            case ONE_FAILED:
                return depends.stream().noneMatch(failed::contains);
            default:
                break;
        }
        if (depends.isEmpty()) {
            return false;
        }
        boolean all = true;
        for (String dependency : depends) {
            if (failed.contains(dependency)) {
                return true;
            }
            boolean isSkipped = skipped.contains(dependency);
            if (isSkipped && this.tasks.get(dependency) instanceof ConditionTask) {
                return true;
            }
            all &= isSkipped;
        }
        return all;
    }

    /** True for a workflow run status that will not move anymore (succeeded, failed, killed…). */
    public static boolean terminal(String status) {
        if (status == null) {
            return false;
        }
        return switch (status.toLowerCase(java.util.Locale.ROOT)) {
            case "complete", "completed", "succeeded", "failed", "error", "killed", "cancelled", "canceled" -> true;
            default -> false;
        };
    }

    /**
     * The {@code name=value} parameters, in order. An identifier name (letter or {@code _}, then letters,
     * digits, {@code _ . -}), a value of at most {@value #MAX_PARAMETER_VALUE} characters, at most
     * {@value #MAX_PARAMETERS} parameters; a repeated name keeps the last value.
     *
     * @throws IllegalArgumentException with the readable reason
     */
    public static Map<String, String> parameters(List<String> entries) {
        Map<String, String> parsed = new LinkedHashMap<>();
        if (entries == null) {
            return parsed;
        }
        if (entries.size() > MAX_PARAMETERS) {
            throw new IllegalArgumentException("at most " + MAX_PARAMETERS + " parameters");
        }
        for (String entry : entries) {
            int equals = entry == null ? -1 : entry.indexOf('=');
            if (equals < 1) {
                throw new IllegalArgumentException("'" + entry + "' is not of the form name=value");
            }
            String name = entry.substring(0, equals);
            String value = entry.substring(equals + 1);
            if (!PARAMETER_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("invalid parameter name '" + name + "'");
            }
            if (value.length() > MAX_PARAMETER_VALUE) {
                throw new IllegalArgumentException("value of '" + name + "' longer than " + MAX_PARAMETER_VALUE + " characters");
            }
            if (parsed.put(name, value) != null) {
                throw new IllegalArgumentException("duplicate parameter '" + name + "'");
            }
        }
        return parsed;
    }

    /**
     * The parameters as a JSON object, bounded to {@value #MAX_PARAMETERS_JSON} characters
     * ({@code GRAAL_WORKFLOW_PARAMETERS}).
     */
    public static String parametersJson(Map<String, String> parameters) {
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append(quote(entry.getKey())).append(':').append(quote(entry.getValue()));
        }
        json.append('}');
        if (json.length() > MAX_PARAMETERS_JSON) {
            throw new IllegalArgumentException("more than " + MAX_PARAMETERS_JSON + " characters once in JSON");
        }
        return json.toString();
    }

    private static String quote(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    /** True when all steps have finished without failure (succeeded or skipped). */
    public boolean complete(Set<String> done) {
        return new HashSet<>(done).containsAll(this.tasks.keySet());
    }
}
