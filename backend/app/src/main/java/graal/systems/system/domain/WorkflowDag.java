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
 * Le graphe d'un workflow, exécuté DANS graal-api (R2.3, ADR 0018) à la place d'un CR Argo.
 *
 * <p>Une étape démarre quand TOUTES ses {@code depends} sont terminées sans échec (réussies ou
 * sautées). Les types admis, et ce que le moteur ({@code WorkflowEngine}) en fait :
 * <ul>
 *   <li>{@link JobTask} : un run normal du job {@code ref} ; avec {@code success_condition} (2026-11-05, aussi pour
 *   un {@link ScriptTask}), la tentative ne réussit que si l'expression tient sur les résultats de SON run
 *   ({@code results.<clé>}, alias {@code outputs}) — {@link #successCondition} ;</li>
 *   <li>{@link ScriptTask} (2026-10-19) : un run d'un job {@code bash} GÉRÉ par graal (portée
 *   {@code system}, invisible des listes), donc les mêmes garanties qu'un job bash : pod PSA restricted,
 *   NetworkPolicy du run, image {@code graal.runtime.images.bash}, aucune identité ni secret ;</li>
 *   <li>{@link WorkflowTask} (2026-10-19) : un run du workflow {@code ref} (même projet), attendu
 *   jusqu'à sa fin ; jamais de cycle, au plus {@link #MAX_NESTING} niveaux ;</li>
 *   <li>{@link TimeTask} (2026-10-19) : une attente, sans pod ;</li>
 *   <li>{@link ConditionTask} (2026-10-19) : {@link WorkflowCondition} sur les étapes amont ; fausse,
 *   elle est sautée avec tout ce qui en dépend ;</li>
 *   <li>{@link ErrorTask} (2026-10-19) : fait échouer le run avec son {@code message} ;</li>
 *   <li>{@link StartTask} / {@link EndTask} : des jalons.</li>
 * </ul>
 *
 * <p><b>Sauts.</b> Une étape est SAUTÉE si l'une de ses dépendances est une {@link ConditionTask}
 * sautée (fausse, ou elle-même sautée), ou si TOUTES ses dépendances sont sautées. Une jonction
 * ({@code fin} après deux branches dont une seule a tourné) part donc normalement.
 *
 * <p><b>Droits.</b> Tout type qui LANCE quelque chose ({@link JobTask}, {@link ScriptTask},
 * {@link WorkflowTask}) est contrôlé par {@code WorkflowManager#checkTasks} à l'écriture ET au
 * lancement, sous l'autorisation de l'appelant ; le moteur, qui lance en système, revérifie le projet
 * avant chaque étape. C'est la faille corrigée le 2026-10-01 pour les jobs : ne pas admettre un nouveau
 * type lanceur sans ce contrôle.
 */
public final class WorkflowDag {

    /** Plafond des reprises d'une étape (F3.9, 2026-10-10) : au plus 11 tentatives. */
    public static final int MAX_RETRIES = 10;
    /** Délai par défaut avant une reprise, en secondes. */
    public static final int DEFAULT_RETRY_DELAY_SECONDS = 10;
    /** Plafond du délai avant une reprise : un jour. */
    public static final int MAX_RETRY_DELAY_SECONDS = 86_400;
    /** Plafond d'une attente {@link TimeTask#getDurationSeconds()} : sept jours (le délai du run s'applique aussi). */
    public static final int MAX_WAIT_SECONDS = 7 * 86_400;
    /** Plafond de la taille d'un script, en caractères. */
    public static final int MAX_SCRIPT_LENGTH = 65_536;
    /** Plafond du délai d'une étape ({@code timeout_seconds}, lot L2, 2026-10-21) : un jour. */
    public static final int MAX_TIMEOUT_SECONDS = 86_400;
    /** Plafond du nombre de paramètres d'un run, ou d'une étape (lot L2, 2026-10-21). */
    public static final int MAX_PARAMETERS = 64;
    /** Plafond de la taille des paramètres sérialisés en JSON ({@code GRAAL_WORKFLOW_PARAMETERS}), en caractères. */
    public static final int MAX_PARAMETERS_JSON = 8_192;
    private static final java.util.regex.Pattern PARAMETER_NAME = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");
    /** Plafond de la taille des valeurs de paramètres, en caractères. */
    public static final int MAX_PARAMETER_VALUE = 1_024;
    /** Plafond de l'imbrication des sous-workflows : un workflow, et au plus 5 niveaux sous lui. */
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
     * La règle de déclenchement d'une étape (lot L2, 2026-10-21), au sens d'Airflow :
     * <ul>
     *   <li>{@link #ALL_SUCCESS} (défaut) : démarre si toutes ses dépendances ont réussi ou ont été sautées ;
     *   si l'une a ÉCHOUÉ, elle est sautée ;</li>
     *   <li>{@link #ALL_DONE} : démarre dès que toutes ses dépendances sont terminées, réussies, sautées OU
     *   en échec (réappliquer des droits, nettoyer) ; jamais sautée ;</li>
     *   <li>{@link #ONE_FAILED} : démarre quand toutes ses dépendances sont terminées ET qu'au moins une a
     *   échoué (compensation) ; sinon elle est sautée.</li>
     * </ul>
     * Le run reste en échec si une étape a échoué définitivement, même si une étape {@code all_done} a réussi
     * ensuite.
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

        /** La règle de ce nom ({@code null} ou vide = le défaut), ou {@code null} si elle est inconnue. */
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

    /** Valide le workflow et rend son graphe : noms uniques, dépendances connues, aucun cycle. */
    public static WorkflowDag of(Workflow workflow) {
        List<Task> list = workflow.getTasks() == null ? List.of() : workflow.getTasks();
        if (list.isEmpty()) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("aucune étape");
        }
        Map<String, Task> tasks = new LinkedHashMap<>();
        for (Task task : list) {
            if (task == null) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape vide");
            }
            checkOwnFields(task, workflow.getId());
            if (task.getRetries() != null && (task.getRetries() < 0 || task.getRetries() > MAX_RETRIES)) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : retries entre 0 et " + MAX_RETRIES);
            }
            if (task.getRetryDelaySeconds() != null && (task.getRetryDelaySeconds() < 0 || task.getRetryDelaySeconds() > MAX_RETRY_DELAY_SECONDS)) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : retry_delay_seconds entre 0 et " + MAX_RETRY_DELAY_SECONDS);
            }
            checkSemantics(task);
            if (StringUtils.isBlank(task.getName()) || tasks.putIfAbsent(task.getName(), task) != null) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("nom d'étape vide ou en double : " + task.getName());
            }
        }
        for (Task task : tasks.values()) {
            for (String dependency : dependsOf(task)) {
                if (!tasks.containsKey(dependency)) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("« " + task.getName() + " » dépend de « " + dependency + " », inconnue");
                }
            }
        }
        for (String name : tasks.keySet()) {
            String base = WorkflowRunStep.baseName(name);
            if (!base.equals(name) && tasks.containsKey(base) && tasks.get(base).getForEach() != null) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("nom d'étape « " + name + " » réservé aux éléments de « " + base + " »");
            }
        }
        WorkflowDag dag = new WorkflowDag(tasks, new HashMap<>());
        dag.checkAcyclic();
        dag.checkConditions();
        dag.checkTemplates();
        return dag;
    }

    /**
     * Lot L2 (2026-10-21) : les bornes de la sémantique d'une étape (délai, règle de déclenchement, paramètres par
     * défaut). Partagé entre {@link #of} (au lancement) et {@link #checkWritable} (à l'écriture du workflow).
     */
    private static void checkSemantics(Task task) {
        int maxTimeout = task instanceof WaitTask || task instanceof ApprovalTask ? MAX_WAIT_TIMEOUT_SECONDS : MAX_TIMEOUT_SECONDS;
        if (task.getTimeoutSeconds() != null && (task.getTimeoutSeconds() < 1 || task.getTimeoutSeconds() > maxTimeout)) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : timeout_seconds entre 1 et " + maxTimeout);
        }
        checkFanOutAndTarget(task);
        if (task instanceof AgentTask agent) {
            // ADR 0102 §7 : refusé dès l'écriture (création, PATCH, application), pas seulement au lancement.
            checkAgentProvider(agent);
        }
        if (TriggerRule.parse(task.getTriggerRule()) == null) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : trigger_rule « " + task.getTriggerRule()
                    + " » inconnue (all_success, all_done ou one_failed)");
        }
        List<String> stepParameters = stepParameters(task);
        if (stepParameters != null) {
            try {
                parametersJson(parameters(stepParameters));
            } catch (IllegalArgumentException e) {
                throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : parameters, " + e.getMessage());
            }
        }
        String successCondition = successCondition(task);
        if (successCondition != null) {
            WorkflowCondition parsed;
            try {
                parsed = WorkflowCondition.parse(successCondition);
            } catch (IllegalArgumentException e) {
                throw invalid(task, "success_condition invalide, " + e.getMessage());
            }
            // Les étapes citées (en amont) ne se vérifient qu'avec le graphe, dans checkTemplates.
            checkCited(task, "success_condition", Set.of(), parsed.roots(), Set.of(), WorkflowCondition.OWN_RESULTS);
        }
    }

    /**
     * La condition de réussite d'une étape job ou script (2026-11-05), ou null : elle lit les résultats du run de l'étape
     * ELLE-MÊME ({@code results.<clé>}, alias {@code outputs}), en plus des racines de toute expression.
     */
    public static String successCondition(Task task) {
        return switch (task) {
            case JobTask job -> job.getSuccessCondition();
            case ScriptTask script -> script.getSuccessCondition();
            default -> null;
        };
    }

    /** À l'ÉCRITURE d'un workflow : {@code max_active_runs} ≥ 1 et la sémantique de chaque étape (400 {@code WORKFLOW_INVALID}). */
    public static void checkWritable(Workflow workflow) {
        if (workflow.getMaxActiveRuns() != null && workflow.getMaxActiveRuns() < 1) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("max_active_runs doit être au moins 1");
        }
        if (workflow.getFailurePolicy() != null && !graal.systems.system.Workflow.FAILURE_POLICY_STOP.equals(workflow.getFailurePolicy())
                && !graal.systems.system.Workflow.FAILURE_POLICY_DOWNSTREAM.equals(workflow.getFailurePolicy())) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("failure_policy : stop ou downstream");
        }
        if (workflow.getMaxParallelTasks() != null && (workflow.getMaxParallelTasks() < 1 || workflow.getMaxParallelTasks() > MAX_PARALLEL_TASKS)) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("max_parallel_tasks entre 1 et " + MAX_PARALLEL_TASKS);
        }
        // Décision du 2026-11-05 : un cron lance ses runs seul ; sans cible, chaque échéance finissait en 400.
        if (workflow.getSchedule() instanceof graal.systems.system.CronSchedule cron
                && StringUtils.isBlank(cron.getInfrastructureId()) && StringUtils.isBlank(cron.getDeviceId())) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException(
                    "schedule : un workflow planifié par cron nomme son infrastructure_id (ou son device_id), où tourneront ses runs");
        }
        try {
            WorkflowInputs.check(workflow.getInputs());
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("inputs : " + e.getMessage());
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
        return StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : " + why);
    }

    private static void oneOf(Task task, String field, String value, Set<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw invalid(task, field + " « " + value + " » inconnu (" + String.join(", ", new java.util.TreeSet<>(allowed)) + ")");
        }
    }

    private static void required(Task task, String field, String value) {
        if (StringUtils.isBlank(value)) {
            throw invalid(task, field + " est obligatoire");
        }
    }

    private static void bounded(Task task, String field, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            throw invalid(task, field + " entre " + min + " et " + max);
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
                throw invalid(task, "for_each n'est pas permis sur ce type d'étape");
            }
            if (task.getForEach().isBlank() || task.getForEach().length() > 4096) {
                throw invalid(task, "for_each vide ou de plus de 4096 caractères");
            }
            String text = task.getForEach().strip();
            if (!WorkflowTemplate.isTemplate(text)) {
                Object literal = literalArray(text);
                if (!(literal instanceof List<?> list) || list.size() > MAX_ITEMS) {
                    throw invalid(task, "for_each doit être un gabarit {{ … }} ou un tableau JSON d'au plus " + MAX_ITEMS + " éléments");
                }
            }
        }
        bounded(task, "max_parallel", task.getMaxParallel(), 1, MAX_PARALLEL);
        if (task.getLock() != null && !LOCK_NAME.matcher(task.getLock()).matches()) {
            throw invalid(task, "lock « " + task.getLock() + " » invalide ([A-Za-z0-9_.:-], 128 caractères au plus)");
        }
        boolean infrastructure = StringUtils.isNotBlank(task.getInfrastructureId());
        boolean device = StringUtils.isNotBlank(task.getDeviceId());
        if (infrastructure || device) {
            if (!(task instanceof JobTask || task instanceof ScriptTask)) {
                throw invalid(task, "infrastructure_id et device_id ne valent que pour une étape job ou script");
            }
            if (infrastructure && device) {
                throw invalid(task, "au plus un de infrastructure_id et device_id");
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
            throw invalid(task, field + " invalide, " + e.getMessage());
        }
    }

    private static void checkHttp(HttpTask http) {
        boolean connection = StringUtils.isNotBlank(http.getConnectionId());
        boolean url = StringUtils.isNotBlank(http.getUrl());
        if (connection == url) {
            throw invalid(http, "exactement un de connection_id et url");
        }
        if (url && !(http.getUrl().startsWith("https://") || http.getUrl().startsWith("http://"))) {
            throw invalid(http, "url doit commencer par http:// ou https://");
        }
        oneOf(http, "method", http.getMethod(), HTTP_METHODS);
        if (http.getHeaders() != null) {
            for (String header : http.getHeaders().keySet()) {
                String lower = header == null ? "" : header.toLowerCase(java.util.Locale.ROOT);
                if (FORBIDDEN_HEADERS.contains(lower) || lower.startsWith("proxy-") || lower.isBlank()) {
                    throw invalid(http, "en-tête « " + header + " » refusé (les identifiants viennent de la connexion)");
                }
            }
        }
        if (http.getBody() != null && http.getBody().length() > 65_536) {
            throw invalid(http, "body de plus de 65536 caractères");
        }
        if (http.getExpectedStatus() != null) {
            for (Integer status : http.getExpectedStatus()) {
                if (status == null || status < 100 || status > 599) {
                    throw invalid(http, "expected_status entre 100 et 599");
                }
            }
        }
        checkExpression(http, "success_condition", http.getSuccessCondition());
    }

    /**
     * ADR 0102 §7 (2026-11-12) : les fournisseurs de l'étape {@code agent} sont {@link AgentTask#PROVIDERS}, des protocoles
     * publics. Un autre — un fournisseur retiré, lu dans un workflow écrit avant — est refusé à l'écriture
     * ({@link #checkWritable}) comme au lancement ({@link #of}) : 400 {@code WORKFLOW_INVALID} qui le nomme, jamais un
     * aiguillage vers {@code llm}.
     */
    private static void checkAgentProvider(AgentTask agent) {
        oneOf(agent, "provider", agent.getProvider() == null ? AgentTask.LLM : agent.getProvider(), AgentTask.PROVIDERS);
    }

    private static void checkAgent(AgentTask agent) {
        String provider = agent.getProvider() == null ? AgentTask.LLM : agent.getProvider();
        checkAgentProvider(agent);
        required(agent, "prompt", agent.getPrompt());
        if (agent.getPrompt().length() > 32_768 || (agent.getSystem() != null && agent.getSystem().length() > 32_768)) {
            throw invalid(agent, "prompt ou system de plus de 32768 caractères");
        }
        oneOf(agent, "output_format", agent.getOutputFormat(), Set.of("text", "json"));
        if (agent.getTemperature() != null && (agent.getTemperature() < 0 || agent.getTemperature() > 2)) {
            throw invalid(agent, "temperature entre 0 et 2");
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
                    throw invalid(inference, "prompt ou input est obligatoire");
                }
            }
        }
        if (inference.getInput() != null && inference.getInput().length() > 1_048_576) {
            throw invalid(inference, "input de plus de 1 Mio");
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
            throw invalid(catalog, "upstream : de 1 à 64 entités");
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
                    throw invalid(wait, "exactement un de connection_id et url");
                }
                checkExpression(wait, "condition", wait.getCondition());
            }
            case WaitTask.OBJECT -> {
                required(wait, "bucket_id", wait.getBucketId());
                required(wait, "prefix", wait.getPrefix());
            }
            default -> {
                if (StringUtils.isNotBlank(wait.getJobId()) == StringUtils.isNotBlank(wait.getWorkflowId())) {
                    throw invalid(wait, "exactement un de job_id et workflow_id");
                }
                String since = wait.getSince();
                if (since != null && !since.equals("run_start") && !since.equals("logical_date")) {
                    try {
                        java.time.Duration.parse(since);
                    } catch (java.time.format.DateTimeParseException e) {
                        throw invalid(wait, "since : run_start, logical_date ou une durée ISO-8601 (P1D)");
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
                    throw invalid(task, field.getKey() + " : gabarit invalide, " + e.getMessage());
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
     * Les étapes citées sont en amont ; {@code item} n'est lu que sous for_each ; les racines propres à un champ
     * ({@code response} d'un appel, {@code results}/{@code outputs} d'un run) ne sont lues que là où elles existent
     * ({@code own}).
     */
    private static void checkCited(Task task, String field, Set<String> steps, Set<String> roots, Set<String> ancestors,
                                   Set<String> own) {
        for (String cited : steps) {
            if (!ancestors.contains(cited)) {
                throw invalid(task, field + " cite « " + cited + " », qui n'est pas en amont de l'étape");
            }
        }
        if ((roots.contains("item") || roots.contains("item_index")) && task.getForEach() == null) {
            throw invalid(task, field + " lit item, qui n'existe que dans une étape à for_each");
        }
        if (roots.contains("response") && !own.contains("response")) {
            throw invalid(task, field + " lit response, qui n'existe que dans success_condition (http) et condition (wait)");
        }
        for (String root : WorkflowCondition.OWN_RESULTS) {
            if (roots.contains(root) && !own.contains(root)) {
                throw invalid(task, field + " lit " + root + ", qui n'existe que dans success_condition (job, script) ;"
                        + " ailleurs, steps.<nom>.outputs");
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

    /** Les champs propres à chaque type. */
    private static void checkOwnFields(Task task, String workflowId) {
        String name = task.getName();
        switch (task) {
            case JobTask job -> {
                if (StringUtils.isBlank(job.getRef())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » sans job (ref)");
                }
            }
            case WorkflowTask sub -> {
                if (StringUtils.isBlank(sub.getRef())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » sans workflow (ref)");
                }
                if (sub.getRef().equals(workflowId)) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » : un workflow ne se lance pas lui-même");
                }
            }
            case ScriptTask script -> {
                if (StringUtils.isBlank(script.getScript())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » sans script");
                }
                if (script.getScript().length() > MAX_SCRIPT_LENGTH) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » : script de plus de " + MAX_SCRIPT_LENGTH + " caractères");
                }
            }
            case TimeTask time -> {
                boolean duration = time.getDurationSeconds() != null;
                boolean until = time.getUntil() != null;
                if (duration == until) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » : exactement un de duration_seconds ou until");
                }
                if (duration && (time.getDurationSeconds() < 0 || time.getDurationSeconds() > MAX_WAIT_SECONDS)) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » : duration_seconds entre 0 et " + MAX_WAIT_SECONDS);
                }
            }
            case ConditionTask condition -> {
                if (StringUtils.isBlank(condition.getExpression())) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » sans expression");
                }
            }
            case ErrorTask error -> {
                if (error.getMessage() != null && error.getMessage().length() > 4096) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » : message de plus de 4096 caractères");
                }
            }
            case HttpTask http -> checkHttp(http);
            case AgentTask agent -> checkAgent(agent);
            case InferenceTask inference -> checkInference(inference);
            case CatalogTask catalog -> checkCatalog(catalog);
            case WaitTask wait -> checkWait(wait);
            case ApprovalTask approval -> {
                if (approval.getMessage() != null && approval.getMessage().length() > 4096) {
                    throw invalid(approval, "message de plus de 4096 caractères");
                }
                if (approval.getApprovers() != null && approval.getApprovers().size() > 64) {
                    throw invalid(approval, "au plus 64 approvers");
                }
                oneOf(approval, "on_timeout", approval.getOnTimeout(), Set.of("fail", "approve", "skip"));
            }
            case StartTask start -> {
                // jalon
            }
            case EndTask end -> {
                // jalon
            }
            default -> throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + name + " » : type inconnu "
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
            throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("cycle de dépendances passant par « " + name + " »");
        }
        state.put(name, 1);
        for (String dependency : dependsOf(this.tasks.get(name))) {
            visit(dependency, state);
        }
        state.put(name, 2);
    }

    /** Chaque condition s'analyse, et ne cite que des étapes en amont d'elle. */
    private void checkConditions() {
        for (Task task : this.tasks.values()) {
            if (task instanceof ConditionTask condition) {
                WorkflowCondition parsed;
                try {
                    parsed = WorkflowCondition.parse(condition.getExpression());
                } catch (IllegalArgumentException e) {
                    throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : expression invalide, " + e.getMessage());
                }
                Set<String> ancestors = ancestors(task.getName());
                for (String cited : parsed.references()) {
                    if (!ancestors.contains(cited)) {
                        throw StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("étape « " + task.getName() + " » : l'expression cite « "
                                + cited + " », qui n'est pas en amont de la condition");
                    }
                }
                this.conditions.put(task.getName(), parsed);
            }
        }
    }

    /** Les étapes dont {@code name} dépend, directement ou non. */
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

    /** La condition analysée d'une {@link ConditionTask}. */
    public WorkflowCondition condition(String name) {
        return this.conditions.get(name);
    }

    /** Les étapes qui lancent un run (de job ou de workflow) : seules elles se reprennent. */
    public static boolean launches(Task task) {
        return task instanceof JobTask || task instanceof ScriptTask || task instanceof WorkflowTask;
    }

    /** The task of a step row, an item row {@code name[i]} included. */
    public Task taskOf(String stepName) {
        Task task = this.tasks.get(stepName);
        return task != null ? task : this.tasks.get(WorkflowRunStep.baseName(stepName));
    }

    /** Le nombre de tentatives permises pour une étape : 1 + ses reprises (1 pour une étape qui ne lance rien). */
    public static int maxAttempts(Task task) {
        boolean call = task instanceof HttpTask || task instanceof AgentTask || task instanceof InferenceTask || task instanceof CatalogTask;
        if (!launches(task) && !call) {
            return 1;
        }
        return 1 + (task.getRetries() == null ? 0 : Math.max(0, Math.min(MAX_RETRIES, task.getRetries())));
    }

    /** Le délai avant une reprise de l'étape. */
    public static java.time.Duration retryDelay(Task task) {
        int seconds = task.getRetryDelaySeconds() == null ? DEFAULT_RETRY_DELAY_SECONDS
                : Math.max(0, Math.min(MAX_RETRY_DELAY_SECONDS, task.getRetryDelaySeconds()));
        return java.time.Duration.ofSeconds(seconds);
    }

    /** La règle de déclenchement d'une étape (défaut {@link TriggerRule#ALL_SUCCESS}). */
    public static TriggerRule rule(Task task) {
        TriggerRule rule = TriggerRule.parse(task.getTriggerRule());
        return rule == null ? TriggerRule.ALL_SUCCESS : rule;
    }

    /** Vrai si au moins une étape sort de la règle par défaut : le moteur ne s'arrête alors pas net sur un échec. */
    public boolean usesTriggerRules() {
        return this.tasks.values().stream().anyMatch(task -> rule(task) != TriggerRule.ALL_SUCCESS);
    }

    /**
     * Les étapes prêtes : pas encore lancées, et dont toutes les dépendances sont terminées sans échec
     * ({@code done} = réussies ou sautées).
     */
    public List<Task> ready(Set<String> done, Set<String> started) {
        return ready(done, Set.of(), started);
    }

    /**
     * Les étapes prêtes (lot L2, 2026-10-21) : pas encore lancées, et dont TOUTES les dépendances sont
     * terminées — réussies ou sautées ({@code done}), ou en échec définitif ({@code failed}). Prête ne veut
     * pas dire lancée : {@link #skipped(Task, Set, Set)} dit si la règle de l'étape ({@link TriggerRule})
     * la fait sauter. Sans échec, c'est le comportement d'avant.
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
     * Vrai si une étape prête doit être SAUTÉE : une de ses dépendances est une condition sautée, ou
     * toutes ses dépendances (au moins une) sont sautées.
     */
    public boolean skipped(Task task, Set<String> skipped) {
        return skipped(task, skipped, Set.of());
    }

    /**
     * Vrai si une étape prête doit être SAUTÉE (lot L2, 2026-10-21), selon sa {@link TriggerRule} :
     * <ul>
     *   <li>{@code all_done} : jamais ;</li>
     *   <li>{@code one_failed} : quand aucune de ses dépendances n'a échoué (rien à compenser) ;</li>
     *   <li>{@code all_success} : quand une dépendance a échoué, quand une dépendance est une
     *   {@link ConditionTask} sautée, ou quand toutes ses dépendances (au moins une) sont sautées.</li>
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

    /** Vrai pour un statut de run de workflow qui ne bougera plus (réussi, en échec, tué…). */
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
     * Les paramètres {@code nom=valeur}, dans l'ordre. Un nom d'identifiant (lettre ou {@code _}, puis lettres,
     * chiffres, {@code _ . -}), une valeur d'au plus {@value #MAX_PARAMETER_VALUE} caractères, au plus
     * {@value #MAX_PARAMETERS} paramètres ; un nom répété garde la dernière valeur.
     *
     * @throws IllegalArgumentException avec la raison lisible
     */
    public static Map<String, String> parameters(List<String> entries) {
        Map<String, String> parsed = new LinkedHashMap<>();
        if (entries == null) {
            return parsed;
        }
        if (entries.size() > MAX_PARAMETERS) {
            throw new IllegalArgumentException("au plus " + MAX_PARAMETERS + " paramètres");
        }
        for (String entry : entries) {
            int equals = entry == null ? -1 : entry.indexOf('=');
            if (equals < 1) {
                throw new IllegalArgumentException("« " + entry + " » n'est pas de la forme nom=valeur");
            }
            String name = entry.substring(0, equals);
            String value = entry.substring(equals + 1);
            if (!PARAMETER_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("nom de paramètre « " + name + " » invalide");
            }
            if (value.length() > MAX_PARAMETER_VALUE) {
                throw new IllegalArgumentException("valeur de « " + name + " » de plus de " + MAX_PARAMETER_VALUE + " caractères");
            }
            if (parsed.put(name, value) != null) {
                throw new IllegalArgumentException("paramètre « " + name + " » en double");
            }
        }
        return parsed;
    }

    /** Les paramètres en objet JSON, borné à {@value #MAX_PARAMETERS_JSON} caractères ({@code GRAAL_WORKFLOW_PARAMETERS}). */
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
            throw new IllegalArgumentException("plus de " + MAX_PARAMETERS_JSON + " caractères une fois en JSON");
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

    /** Vrai quand toutes les étapes sont terminées sans échec (réussies ou sautées). */
    public boolean complete(Set<String> done) {
        return new HashSet<>(done).containsAll(this.tasks.keySet());
    }
}
