package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.LineageRepositoryAdapter.ColumnUse;
import graal.systems.system.adapter.LineageRepositoryAdapter.DatasetUse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0105, lot H9: what {@link LineageManager} retains from REAL openlineage-spark 1.54.0 events (fixture
 * captured on 2026-11-04 on the rebuilt spark-py image). The naming is that of the Spark integration: for a
 * hadoop-type Iceberg catalog, namespace {@code file} and name = path of the table in the warehouse; the schema
 * of the outputs is carried (fields and types).
 */
class LineageManagerSparkEventsTest {

    @Test
    @DisplayName("output datasets of the real Spark events: the Iceberg table and its schema (id long, grp string)")
    @SuppressWarnings("unchecked")
    void realSparkOutputsAreCollected() throws Exception {
        String fixture;
        try (var in = getClass().getResourceAsStream("/lineage/openlineage-spark-1.54.0-iceberg.log")) {
            fixture = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        JsonMapper json = JsonMapper.builder().build();
        Map<String, DatasetUse> datasets = new LinkedHashMap<>();
        List<ColumnUse> columns = new ArrayList<>();
        for (String line : fixture.split("\n")) {
            Map<String, Object> event = json.readValue(line.substring("GRAAL_OPENLINEAGE ".length()), Map.class);
            LineageManager.collect(event.get("inputs"), "in", datasets, null);
            LineageManager.collect(event.get("outputs"), "out", datasets, columns);
        }
        assertThat(datasets).containsKey("out|file|/tmp/iceberg-warehouse/smoke/t");
        DatasetUse t = datasets.get("out|file|/tmp/iceberg-warehouse/smoke/t");
        assertThat(t.fields()).extracting(f -> f.getName() + ":" + f.getType()).containsExactly("id:long", "grp:string");
        assertThat(datasets.keySet()).allMatch(k -> k.contains("|file|/tmp/iceberg-warehouse/smoke/"));
    }
}
