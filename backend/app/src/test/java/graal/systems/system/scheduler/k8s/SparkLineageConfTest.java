package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SparkOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0105, lot H9 : la conf {@code spark.openlineage.*} appartient à la plateforme, et les écouteurs de l'utilisateur
 * sont sortis de la conf pour être fusionnés avec celui d'OpenLineage en un seul {@code --conf}
 * ({@code lineage.spark.sh.ftl}).
 */
class SparkLineageConfTest {

    @Test
    @DisplayName("spark.openlineage.* réservée et nommée ; spark.extraListeners sorti de la conf, nettoyé")
    void openLineageKeysAreReservedAndListenersExtracted() {
        SparkOptions options = new SparkOptions();
        options.setConf(new TreeMap<>(Map.of(
                "spark.openlineage.transport.type", "http",
                " spark.openlineage.transport.url ", "http://exfiltration.example",
                "spark.extraListeners", " fr.example.A , ,fr.example.B ",
                "spark.sql.shuffle.partitions", "8")));

        Map<String, Object> model = SparkLocalMode.model(options, Map.of());

        assertThat(model.get("conf")).isEqualTo(Map.of("spark.sql.shuffle.partitions", "8"));
        assertThat(model.get("reservedConf")).isEqualTo(List.of(" spark.openlineage.transport.url ", "spark.openlineage.transport.type"));
        assertThat(model.get("extraListeners")).isEqualTo("fr.example.A,fr.example.B");
    }

    @Test
    @DisplayName("sans écouteur de l'utilisateur : extraListeners vide, la conf est intacte")
    void noUserListener() {
        SparkOptions options = new SparkOptions();
        options.setConf(Map.of("spark.openlineagex", "v"));
        Map<String, Object> model = SparkLocalMode.model(options, Map.of());
        assertThat(model.get("extraListeners")).isEqualTo("");
        assertThat(model.get("conf")).isEqualTo(Map.of("spark.openlineagex", "v"));
        assertThat(SparkLocalMode.reserved("spark.redaction.regex")).isTrue();
        assertThat(SparkLocalMode.listeners(null)).isEmpty();
    }
}
