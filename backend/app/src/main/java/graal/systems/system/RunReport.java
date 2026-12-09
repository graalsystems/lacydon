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
 * Le rapport d'exécution d'un run, par étape (lot L4, ADR 0083 §4) : un format de la PLATEFORME, pas celui
 * d'un outil. N'importe quel run (dbt, un script Python, une image personnalisée) peut le déclarer en
 * imprimant une ligne {@code GRAAL_RUN_REPORT {…}} dans son journal ; graal le range en base à la fin du run.
 * Le runtime dbt de graal traduit {@code run_results.json} dans ce format ({@code dbt.run.sh.ftl}) : aucune
 * notion propre à dbt n'entre dans l'API, le producteur est un simple libellé ({@code producer}).
 *
 * <p>{@code outcome} est l'issue NORMALISÉE de l'étape ({@link #OUTCOMES}) ; {@code status} garde le mot
 * brut du producteur. Un run sans rapport rend un objet à listes VIDES (200, jamais 404 : la ressource
 * {@code run} existe, c'est son sous-objet qui est vide).
 */
@Data
public class RunReport {

    /** Les issues normalisées d'une étape ; toute autre valeur déclarée devient {@code unknown}. */
    public static final Set<String> OUTCOMES = Set.of("success", "failure", "warning", "skipped", "unknown");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private String runId;
    /** {@code true} si le run a déclaré un rapport et qu'il a été conservé. */
    private boolean available;
    /** Qui a produit le rapport ({@code dbt}, {@code dlt}, le nom d'un script…) : un libellé, sans effet. */
    private String producer;
    private List<Invocation> invocations = new ArrayList<>();
    private List<Step> steps = new ArrayList<>();

    /** Une commande lancée par le run (une commande dbt de la suite, un appel d'outil…). */
    @Data
    public static class Invocation {
        private String command;
        private Integer exitCode;
        /** Secondes. */
        private Double elapsed;
        /** {@code true} si des étapes de cette commande ont été retirées pour tenir dans la borne. */
        private boolean truncated;
    }

    /** Une unité de travail (un modèle, un test, une source, une table chargée…). */
    @Data
    public static class Step {
        private String id;
        private String name;
        /** La nature de l'étape dans le vocabulaire du producteur ({@code model}, {@code test}, {@code table}…). */
        private String kind;
        /** La commande ({@link Invocation#getCommand()}) qui a exécuté l'étape, s'il y en a une. */
        private String invocation;
        /** Le statut brut du producteur. */
        private String status;
        /** L'issue normalisée ({@link #OUTCOMES}). */
        private String outcome;
        private Double durationSeconds;
        private Long rowsAffected;
        /** Lignes en échec (un test qui rend des lignes, des enregistrements rejetés). */
        private Long failures;
        private String message;
        private List<String> dependsOn = new ArrayList<>();
    }

    public static RunReport empty(String runId) {
        RunReport report = new RunReport();
        report.setRunId(runId);
        return report;
    }

    /** Un document illisible rend un rapport vide (il a été validé à l'écriture ; on ne casse pas la lecture). */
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

    /** Un document est-il un rapport ? Vrai pour une carte portant une liste {@code steps}. */
    public static boolean isDocument(Map<String, Object> document) {
        return document != null && document.get("steps") instanceof List<?>;
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asString() : null;
    }
}
