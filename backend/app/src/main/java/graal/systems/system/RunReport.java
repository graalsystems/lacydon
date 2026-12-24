package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The execution report of a run, step by step (lot L4, ADR 0083 §4): a PLATFORM format, not that of any one
 * tool. Any run (dbt, a Python script, a custom image) can declare it by printing a {@code GRAAL_RUN_REPORT
 * {…}} line in its log; graal stores it in the database when the run ends. graal's dbt runtime translates
 * {@code run_results.json} into this format ({@code dbt.run.sh.ftl}): no dbt-specific notion enters the API,
 * the producer is just a label ({@code producer}).
 *
 * <p>{@code outcome} is the NORMALIZED outcome of the step ({@link #OUTCOMES}); {@code status} keeps the
 * producer's raw word. A run without a report returns an object with EMPTY lists (200, never 404: the
 * {@code run} resource exists, it is its sub-object that is empty).
 */
@Data
public class RunReport {

    /** The normalized outcomes of a step; any other declared value becomes {@code unknown}. */
    public static final Set<String> OUTCOMES = Set.of("success", "failure", "warning", "skipped", "unknown");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private String runId;
    /** {@code true} if the run declared a report and it was kept. */
    private boolean available;
    /** Who produced the report ({@code dbt}, {@code dlt}, the name of a script…): a label, with no effect. */
    private String producer;
    private List<Invocation> invocations = new ArrayList<>();
    private List<Step> steps = new ArrayList<>();

    /** A command launched by the run (a dbt command of the sequence, a tool call…). */
    @Data
    public static class Invocation {
        private String command;
        private Integer exitCode;
        /** Seconds. */
        private Double elapsed;
        /** {@code true} if steps of this command were removed to fit within the limit. */
        private boolean truncated;
    }

    /** A unit of work (a model, a test, a source, a loaded table…). */
    @Data
    public static class Step {
        private String id;
        private String name;
        /** The nature of the step in the producer's vocabulary ({@code model}, {@code test}, {@code table}…). */
        private String kind;
        /** The command ({@link Invocation#getCommand()}) that executed the step, if there is one. */
        private String invocation;
        /** The producer's raw status. */
        private String status;
        /** The normalized outcome ({@link #OUTCOMES}). */
        private String outcome;
        private Double durationSeconds;
        private Long rowsAffected;
        /** Failing rows (a test that returns rows, rejected records). */
        private Long failures;
        private String message;
        private List<String> dependsOn = new ArrayList<>();
    }

    public static RunReport empty(String runId) {
        RunReport report = new RunReport();
        report.setRunId(runId);
        return report;
    }

    /** An unreadable document yields an empty report (it was validated on write; we do not break reads). */
    public static RunReport parse(String runId, String document) {
        RunReport report = empty(runId);
        if (document == null || document.isBlank()) {
            return report;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(document);
        } catch (JacksonException e) {
            return report;
        }
        report.setAvailable(true);
        report.setProducer(text(root, "producer"));
        for (JsonNode i : root.path("invocations")) {
            Invocation invocation = new Invocation();
            invocation.setCommand(text(i, "command"));
            invocation.setExitCode(i.hasNonNull("exit_code") ? i.get("exit_code").asInt() : null);
            invocation.setElapsed(i.hasNonNull("elapsed") ? i.get("elapsed").asDouble() : null);
            invocation.setTruncated(i.path("truncated").asBoolean(false));
            report.invocations.add(invocation);
        }
        for (JsonNode s : root.path("steps")) {
            Step step = new Step();
            step.setId(text(s, "id"));
            step.setName(text(s, "name"));
            step.setKind(text(s, "kind"));
            step.setInvocation(text(s, "invocation"));
            step.setStatus(text(s, "status"));
            String outcome = text(s, "outcome");
            step.setOutcome(outcome != null && OUTCOMES.contains(outcome) ? outcome : "unknown");
            step.setDurationSeconds(s.hasNonNull("duration_seconds") ? s.get("duration_seconds").asDouble() : null);
            step.setRowsAffected(s.hasNonNull("rows_affected") ? s.get("rows_affected").asLong() : null);
            step.setFailures(s.hasNonNull("failures") ? s.get("failures").asLong() : null);
            step.setMessage(text(s, "message"));
            for (JsonNode parent : s.path("depends_on")) {
                step.dependsOn.add(parent.asString());
            }
            report.steps.add(step);
        }
        return report;
    }

    /** Is a document a report? True for a map carrying a {@code steps} list. */
    public static boolean isDocument(Map<String, Object> document) {
        return document != null && document.get("steps") instanceof List<?>;
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asString() : null;
    }
}
