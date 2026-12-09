package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/** Lot L4 : le rapport d'exécution que le run déclare, quel que soit son outil. */
class RunReportTest {

    private static final String DOCUMENT = """
            {"producer":"dbt","invocations":[
               {"command":"run","exit_code":0,"elapsed":4.2},
               {"command":"test","exit_code":1,"elapsed":2.0,"truncated":true}],
             "steps":[
               {"id":"model.p.stg","name":"stg","kind":"model","invocation":"run","status":"success","outcome":"success",
                "duration_seconds":1.5,"rows_affected":42,"depends_on":["source.p.raw.t"]},
               {"id":"test.p.not_null_stg_id","name":"not_null_stg_id","kind":"test","invocation":"test","status":"fail",
                "outcome":"failure","duration_seconds":0.3,"failures":3,"message":"Got 3 results, configured to fail if != 0"},
               {"id":"x","status":"bizarre","outcome":"inventé"}]}
            """;

    @Test
    @DisplayName("par étape : issue normalisée, statut brut, durée, lignes touchées, message ; issue inconnue → unknown")
    void parsesPerStep() {
        RunReport report = RunReport.parse("run-1", DOCUMENT);

        assertThat(report.isAvailable()).isTrue();
        assertThat(report.getProducer()).isEqualTo("dbt");
        assertThat(report.getInvocations()).extracting("command", "exitCode", "truncated")
                .containsExactly(tuple("run", 0, false), tuple("test", 1, true));
        assertThat(report.getSteps()).hasSize(3);
        RunReport.Step model = report.getSteps().get(0);
        assertThat(model.getId()).isEqualTo("model.p.stg");
        assertThat(model.getName()).isEqualTo("stg");
        assertThat(model.getKind()).isEqualTo("model");
        assertThat(model.getInvocation()).isEqualTo("run");
        assertThat(model.getOutcome()).isEqualTo("success");
        assertThat(model.getDurationSeconds()).isEqualTo(1.5);
        assertThat(model.getRowsAffected()).isEqualTo(42L);
        assertThat(model.getDependsOn()).containsExactly("source.p.raw.t");
        RunReport.Step failed = report.getSteps().get(1);
        assertThat(failed.getStatus()).isEqualTo("fail");
        assertThat(failed.getOutcome()).isEqualTo("failure");
        assertThat(failed.getFailures()).isEqualTo(3L);
        assertThat(failed.getMessage()).isEqualTo("Got 3 results, configured to fail if != 0");
        assertThat(failed.getRowsAffected()).isNull();
        // une issue hors vocabulaire ne passe pas dans l'API : elle devient unknown, le mot brut reste dans status
        assertThat(report.getSteps().get(2).getOutcome()).isEqualTo("unknown");
        assertThat(report.getSteps().get(2).getStatus()).isEqualTo("bizarre");
    }

    @Test
    @DisplayName("un producteur quelconque (une image personnalisée) : étapes sans invocation, rapport valide")
    void anyProducer() {
        RunReport report = RunReport.parse("run-2", """
                {"producer":"extract","steps":[{"id":"source:hubspot","kind":"table","outcome":"failure","message":"HTTP 503"}]}
                """);

        assertThat(report.getInvocations()).isEmpty();
        assertThat(report.getSteps()).extracting("id", "outcome", "message").containsExactly(tuple("source:hubspot", "failure", "HTTP 503"));
    }

    @Test
    @DisplayName("absent, vide ou illisible : rapport VIDE, pas d'erreur")
    void emptyOrBroken() {
        for (String document : new String[]{null, "", "  ", "{pas du json"}) {
            RunReport report = RunReport.parse("run-1", document);
            assertThat(report.getRunId()).isEqualTo("run-1");
            assertThat(report.isAvailable()).isFalse();
            assertThat(report.getSteps()).isEmpty();
            assertThat(report.getInvocations()).isEmpty();
        }
    }

    @Test
    @DisplayName("la réponse de l'API parle le vocabulaire de la ligne déclarée : snake_case, comme le contrat")
    void servedInSnakeCase() {
        tools.jackson.databind.json.JsonMapper.Builder builder = tools.jackson.databind.json.JsonMapper.builder();
        graal.systems.system.json.CoreJacksonConfigurer.configure(builder);

        String json = builder.build().writeValueAsString(RunReport.parse("run-1", DOCUMENT));

        assertThat(json).contains("\"run_id\":\"run-1\"", "\"exit_code\":0", "\"duration_seconds\":1.5",
                        "\"rows_affected\":42", "\"depends_on\":[\"source.p.raw.t\"]")
                .doesNotContain("runId", "exitCode", "durationSeconds", "rowsAffected", "dependsOn");
    }

    @Test
    @DisplayName("isDocument : une carte portant une liste steps, rien d'autre")
    void isDocument() {
        assertThat(RunReport.isDocument(Map.of("steps", List.of()))).isTrue();
        assertThat(RunReport.isDocument(Map.of("commands", List.of()))).isFalse();
        assertThat(RunReport.isDocument(Map.of("steps", "non"))).isFalse();
        assertThat(RunReport.isDocument(null)).isFalse();
    }
}
