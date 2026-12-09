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
 * ADR 0105, lot H9 : ce que {@link LineageManager} retient de VRAIS événements d'openlineage-spark 1.54.0 (fixture
 * capturée le 2026-11-04 sur l'image spark-py reconstruite). Le nommage est celui de l'intégration Spark : pour un
 * catalogue Iceberg de type hadoop, espace {@code file} et nom = chemin de la table dans l'entrepôt ; le schéma des
 * sorties est porté (champs et types).
 */
class LineageManagerSparkEventsTest {

    @Test
    @DisplayName("jeux de sortie des vrais événements Spark : la table Iceberg et son schéma (id long, grp string)")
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
