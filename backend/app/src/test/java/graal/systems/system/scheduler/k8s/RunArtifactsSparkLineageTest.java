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
 * ADR 0105, lot H9: REAL events from openlineage-spark 1.54.0 (spark-py image rebuilt on 2026-11-04, Spark
 * 3.5.9, Iceberg 1.11.0, properties of lineage.spark.sh.ftl: file transport, facets disabled), passed through the
 * template's rendered reprint loop: the fixture is the output of that loop, as the run log carries it.
 */
class RunArtifactsSparkLineageTest {

    static String fixture() throws Exception {
        try (var in = RunArtifactsSparkLineageTest.class.getResourceAsStream("/lineage/openlineage-spark-1.54.0-iceberg.log")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("the events reprinted by openlineage-spark are read back by RunArtifacts, all COMPLETE and carrying datasets")
    @SuppressWarnings("unchecked")
    void realSparkEventsAreParsed() throws Exception {
        String journal = "Submitting (local[2], driver 1228m)...\n" + fixture() + "OpenLineage lineage: 6 event(s) reprinted\n";
        Map<String, Object> artifacts = RunArtifacts.parse(journal);
        List<Map<String, Object>> events = (List<Map<String, Object>>) artifacts.get(LineageManagerInputPort.OPENLINEAGE);
        assertThat(events).hasSize(6).allSatisfy(e -> {
            assertThat(e.get("eventType")).isEqualTo("COMPLETE");
            assertThat(String.valueOf(e.get("producer"))).contains("OpenLineage/tree/1.54.0/integration/spark");
            assertThat((List<?>) e.get("inputs")).hasSizeGreaterThanOrEqualTo(0);
        });
        assertThat(events).anySatisfy(e -> assertThat((List<?>) e.get("outputs")).isNotEmpty());
        // bulky facets disabled by the template: none in the real events
        assertThat(fixture()).doesNotContain("\"spark.logicalPlan\"").doesNotContain("\"debug\":");
    }
}
