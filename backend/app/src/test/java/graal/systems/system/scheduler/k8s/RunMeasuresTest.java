package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.RunMeasure;
import graal.systems.system.RunMeasures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0111 : la ligne {@code GRAAL_RUN_METRICS} et ses bornes. Un point invalide est ignoré, jamais une erreur. */
class RunMeasuresTest {

    private static RunMeasures.Declared declared(String journal) {
        return (RunMeasures.Declared) RunArtifacts.parse(journal).get(RunMeasures.ARTIFACT);
    }

    @Test
    @DisplayName("une ligne valide : nom, valeur, unité et dimensions (rangées dans l'ordre canonique)")
    void valid() {
        RunMeasures.Declared d = declared("INFO début\nGRAAL_RUN_METRICS {\"metrics\":[{\"name\":\"dbt.nodes\",\"value\":12,"
                + "\"unit\":\"count\",\"dimensions\":{\"status\":\"success\",\"command\":\"run\"}}]}\nINFO fin");
        assertThat(d.ignored()).isZero();
        assertThat(d.points()).hasSize(1);
        RunMeasure p = d.points().get(0);
        assertThat(p.getName()).isEqualTo("dbt.nodes");
        assertThat(p.getValue()).isEqualTo(12.0);
        assertThat(p.getUnit()).isEqualTo("count");
        assertThat(p.getDimensions().keySet()).containsExactly("command", "status");
    }

    @Test
    @DisplayName("points invalides ignorés et comptés : nom, unité, valeur, dimensions hors bornes")
    void invalidPoints() {
        RunMeasures.Declared d = declared("GRAAL_RUN_METRICS {\"metrics\":["
                + "{\"name\":\"Majuscule\",\"value\":1,\"unit\":\"count\"},"
                + "{\"name\":\"ok.un\",\"value\":1,\"unit\":\"furlongs\"},"
                + "{\"name\":\"ok.deux\",\"value\":\"beaucoup\",\"unit\":\"count\"},"
                + "{\"name\":\"ok.trois\",\"value\":1,\"unit\":\"count\",\"dimensions\":{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\",\"d\":\"4\",\"e\":\"5\"}},"
                + "{\"name\":\"ok.quatre\",\"value\":1,\"unit\":\"count\",\"dimensions\":{\"Clé\":\"x\"}},"
                + "{\"name\":\"ok.cinq\",\"value\":1,\"unit\":\"count\",\"dimensions\":{\"k\":\"" + "x".repeat(65) + "\"}},"
                + "42,"
                + "{\"name\":\"bon\",\"value\":2.5,\"unit\":\"seconds\",\"dimensions\":{\"k\":\"" + "x".repeat(64) + "\"}}]}");
        assertThat(d.ignored()).isEqualTo(7);
        assertThat(d.points()).extracting(RunMeasure::getName).containsExactly("bon");
    }

    @Test
    @DisplayName("200 points distincts au plus ; le dernier point de même nom et mêmes dimensions l'emporte")
    void bounds() {
        List<String> points = new ArrayList<>();
        for (int i = 0; i < RunMeasures.MAX_POINTS + 25; i++) {
            points.add("{\"name\":\"m.n" + i + "\",\"value\":" + i + ",\"unit\":\"count\"}");
        }
        RunMeasures.Declared d = declared("GRAAL_RUN_METRICS {\"metrics\":[" + String.join(",", points) + "]}");
        assertThat(d.points()).hasSize(RunMeasures.MAX_POINTS);
        assertThat(d.ignored()).isEqualTo(25);

        RunMeasures.Declared last = declared("GRAAL_RUN_METRICS {\"metrics\":[{\"name\":\"a\",\"value\":1,\"unit\":\"count\"}]}\n"
                + "GRAAL_RUN_METRICS {\"metrics\":[{\"name\":\"a\",\"value\":9,\"unit\":\"count\"}]}");
        assertThat(last.points()).hasSize(1);
        assertThat(last.points().get(0).getValue()).isEqualTo(9.0);
    }

    @Test
    @DisplayName("une ligne de plus de 64 Kio, un JSON cassé ou un tableau nu comptent pour une ligne ignorée")
    void invalidLines() {
        String big = "GRAAL_RUN_METRICS {\"metrics\":[{\"name\":\"a\",\"value\":1,\"unit\":\"count\"}],\"pad\":\""
                + "x".repeat(RunMeasures.MAX_LINE_BYTES) + "\"}";
        RunMeasures.Declared d = declared(big + "\nGRAAL_RUN_METRICS pas du json\nGRAAL_RUN_METRICS [1]");
        assertThat(d.points()).isEmpty();
        assertThat(d.ignored()).isEqualTo(3);
        assertThat(RunArtifacts.parse("INFO rien").get(RunMeasures.ARTIFACT)).isNull();
    }

    @Test
    @DisplayName("NaN et l'infini ne sont pas des mesures ; une dimension numérique ou booléenne est rendue en texte")
    void nonFiniteAndScalars() {
        Map<String, Object> raw = Map.of("name", "a", "value", Double.NaN, "unit", "count");
        assertThat(RunMeasures.point(raw)).isNull();
        RunMeasure p = RunMeasures.point(Map.of("name", "a", "value", 1, "unit", "rows", "dimensions", Map.of("n", 3, "ok", true)));
        assertThat(p).isNotNull();
        assertThat(p.getDimensions()).containsEntry("n", "3").containsEntry("ok", "true");
        assertThat(RunMeasures.ADDITIVE_UNITS).doesNotContain("percent", "ratio").contains("rows", "seconds");
    }
}
