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

/** ADR 0111: the {@code GRAAL_RUN_METRICS} line and its bounds. An invalid point is ignored, never an error. */
class RunMeasuresTest {

    private static RunMeasures.Declared declared(String journal) {
        return (RunMeasures.Declared) RunArtifacts.parse(journal).get(RunMeasures.ARTIFACT);
    }

    @Test
    @DisplayName("a valid line: name, value, unit and dimensions (stored in canonical order)")
    void valid() {
        RunMeasures.Declared d = declared("INFO start\nGRAAL_RUN_METRICS {\"metrics\":[{\"name\":\"dbt.nodes\",\"value\":12,"
                + "\"unit\":\"count\",\"dimensions\":{\"status\":\"success\",\"command\":\"run\"}}]}\nINFO end");
        assertThat(d.ignored()).isZero();
        assertThat(d.points()).hasSize(1);
        RunMeasure p = d.points().get(0);
        assertThat(p.getName()).isEqualTo("dbt.nodes");
        assertThat(p.getValue()).isEqualTo(12.0);
        assertThat(p.getUnit()).isEqualTo("count");
        assertThat(p.getDimensions().keySet()).containsExactly("command", "status");
    }

    @Test
    @DisplayName("invalid points ignored and counted: name, unit, value, dimensions out of bounds")
    void invalidPoints() {
        RunMeasures.Declared d = declared("GRAAL_RUN_METRICS {\"metrics\":["
                + "{\"name\":\"Majuscule\",\"value\":1,\"unit\":\"count\"},"
                + "{\"name\":\"ok.un\",\"value\":1,\"unit\":\"furlongs\"},"
                + "{\"name\":\"ok.two\",\"value\":\"many\",\"unit\":\"count\"},"
                + "{\"name\":\"ok.three\",\"value\":1,\"unit\":\"count\",\"dimensions\":{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\",\"d\":\"4\",\"e\":\"5\"}},"
                + "{\"name\":\"ok.four\",\"value\":1,\"unit\":\"count\",\"dimensions\":{\"Clé\":\"x\"}},"
                + "{\"name\":\"ok.five\",\"value\":1,\"unit\":\"count\",\"dimensions\":{\"k\":\"" + "x".repeat(65) + "\"}},"
                + "42,"
                + "{\"name\":\"bon\",\"value\":2.5,\"unit\":\"seconds\",\"dimensions\":{\"k\":\"" + "x".repeat(64) + "\"}}]}");
        assertThat(d.ignored()).isEqualTo(7);
        assertThat(d.points()).extracting(RunMeasure::getName).containsExactly("bon");
    }

    @Test
    @DisplayName("200 distinct points at most; the last point with the same name and same dimensions wins")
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
    @DisplayName("a line over 64 KiB, broken JSON or a bare array count as one ignored line")
    void invalidLines() {
        String big = "GRAAL_RUN_METRICS {\"metrics\":[{\"name\":\"a\",\"value\":1,\"unit\":\"count\"}],\"pad\":\""
                + "x".repeat(RunMeasures.MAX_LINE_BYTES) + "\"}";
        RunMeasures.Declared d = declared(big + "\nGRAAL_RUN_METRICS not json\nGRAAL_RUN_METRICS [1]");
        assertThat(d.points()).isEmpty();
        assertThat(d.ignored()).isEqualTo(3);
        assertThat(RunArtifacts.parse("INFO nothing").get(RunMeasures.ARTIFACT)).isNull();
    }

    @Test
    @DisplayName("NaN and infinity are not measurements; a numeric or boolean dimension is rendered as text")
    void nonFiniteAndScalars() {
        Map<String, Object> raw = Map.of("name", "a", "value", Double.NaN, "unit", "count");
        assertThat(RunMeasures.point(raw)).isNull();
        RunMeasure p = RunMeasures.point(Map.of("name", "a", "value", 1, "unit", "rows", "dimensions", Map.of("n", 3, "ok", true)));
        assertThat(p).isNotNull();
        assertThat(p.getDimensions()).containsEntry("n", "3").containsEntry("ok", "true");
        assertThat(RunMeasures.ADDITIVE_UNITS).doesNotContain("percent", "ratio").contains("rows", "seconds");
    }
}
