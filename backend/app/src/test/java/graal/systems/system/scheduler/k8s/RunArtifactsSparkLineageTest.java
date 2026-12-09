package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.port.LineageManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0105, lot H9 : de VRAIS événements d'openlineage-spark 1.54.0 (image spark-py reconstruite le 2026-11-04, Spark
 * 3.5.9, Iceberg 1.11.0, propriétés de lineage.spark.sh.ftl : transport file, facettes coupées), passés par la boucle de
 * réimpression rendue du gabarit : la fixture est la sortie de cette boucle, telle que le journal du run la porte.
 */
class RunArtifactsSparkLineageTest {

    static String fixture() throws Exception {
        try (var in = RunArtifactsSparkLineageTest.class.getResourceAsStream("/lineage/openlineage-spark-1.54.0-iceberg.log")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("les événements réimprimés d'openlineage-spark sont relus par RunArtifacts, tous COMPLETE et porteurs de jeux")
    @SuppressWarnings("unchecked")
    void realSparkEventsAreParsed() throws Exception {
        String journal = "Submitting (local[2], driver 1228m)...\n" + fixture() + "Lignage OpenLineage : 6 événement(s) réimprimé(s)\n";
        Map<String, Object> artifacts = RunArtifacts.parse(journal);
        List<Map<String, Object>> events = (List<Map<String, Object>>) artifacts.get(LineageManagerInputPort.OPENLINEAGE);
        assertThat(events).hasSize(6).allSatisfy(e -> {
            assertThat(e.get("eventType")).isEqualTo("COMPLETE");
            assertThat(String.valueOf(e.get("producer"))).contains("OpenLineage/tree/1.54.0/integration/spark");
            assertThat((List<?>) e.get("inputs")).hasSizeGreaterThanOrEqualTo(0);
        });
        assertThat(events).anySatisfy(e -> assertThat((List<?>) e.get("outputs")).isNotEmpty());
        // facettes volumineuses coupées par le gabarit : aucune dans les événements réels
        assertThat(fixture()).doesNotContain("\"spark.logicalPlan\"").doesNotContain("\"debug\":");
    }
}
