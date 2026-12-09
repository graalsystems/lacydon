package graal.systems.system.scheduler.k8s;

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

/** Lot L07 : les lignes de journal qu'un run low-code imprime, relues à la fin du Job. */
class RunArtifactsTest {

    @Test
    @DisplayName("lignage : toutes les lignes (20 au plus) ; qualité et aperçu : la dernière ; le reste ignoré")
    void parse() {
        String journal = String.join("\n",
                "INFO démarrage",
                "GRAAL_OPENLINEAGE {\"eventType\":\"START\"}",
                "GRAAL_QUALITY_REPORT {\"status\":\"passed\"}",
                "2026-10-10 12:00:00 GRAAL_OPENLINEAGE {\"eventType\":\"COMPLETE\"}",
                "GRAAL_QUALITY_REPORT {\"status\":\"failed\"}",
                "GRAAL_PREVIEW {\"task_id\":\"f\",\"rows\":[[1]]}",
                "GRAAL_OPENLINEAGE pas du json",
                "GRAAL_QUALITY_REPORT [1,2]",
                "GRAAL_RUN_RESULTS {\"x\":1}");
        Map<String, Object> a = RunArtifacts.parse(journal);
        assertThat((List<?>) a.get("openlineage")).hasSize(2);
        assertThat(((Map<?, ?>) a.get("quality")).get("status")).isEqualTo("failed");
        assertThat(((Map<?, ?>) a.get("preview")).get("task_id")).isEqualTo("f");
        assertThat(RunArtifacts.parse("rien")).isEmpty();
        assertThat(RunArtifacts.parse(null)).isEmpty();
        assertThat((List<?>) RunArtifacts.parse("GRAAL_OPENLINEAGE {}\n".repeat(RunArtifacts.MAX_EVENTS + 50)).get("openlineage"))
                .hasSize(RunArtifacts.MAX_EVENTS);
    }

    @Test
    @DisplayName("lignage borné en octets, tous événements confondus ; une ligne de lignage au-delà n'est lue comme rien d'autre")
    void lineageIsBoundedInBytes() {
        String big = "GRAAL_OPENLINEAGE {\"eventType\":\"COMPLETE\",\"pad\":\"" + "x".repeat(900_000) + "\"}\n";
        Map<String, Object> a = RunArtifacts.parse(big.repeat(20) + "GRAAL_QUALITY_REPORT {\"status\":\"passed\"}");
        assertThat((List<?>) a.get("openlineage")).hasSize(RunArtifacts.MAX_TOTAL_BYTES / (big.length() - 1)).hasSizeLessThan(20);
        assertThat(((Map<?, ?>) a.get("quality")).get("status")).isEqualTo("passed");
    }

    @Test
    @DisplayName("la fin de journal conservée perd ses lignes de lignage (rangées ailleurs), rien d'autre")
    void retainedLogWithoutLineage() {
        String journal = "2026-11-04T08:00:00Z dbt run\n2026-11-04T08:00:01Z GRAAL_OPENLINEAGE {}\n2026-11-04T08:00:02Z Exit with status 0";
        assertThat(RunArtifacts.stripLineage(journal)).isEqualTo("2026-11-04T08:00:00Z dbt run\n2026-11-04T08:00:02Z Exit with status 0");
        assertThat(RunArtifacts.stripLineage("rien")).isEqualTo("rien");
        assertThat(RunArtifacts.stripLineage(null)).isNull();
    }

    @Test
    @DisplayName("GRAAL_PROBE (test de connexion, ADR 0071 addendum) : la dernière ligne, sous sa clé ; illisible ignorée")
    void probe() {
        String journal = String.join("\n",
                "1 secret(s) du job exposé(s)",
                "GRAAL_PROBE {\"ok\":false,\"status\":null,\"error\":\"timeout\"}",
                "2026-11-04T10:00:00Z GRAAL_PROBE {\"ok\":true,\"status\":200,\"server\":\"nginx\",\"latency_ms\":12,\"error\":null}",
                "GRAAL_PROBE pas du json");
        Map<String, Object> a = RunArtifacts.parse(journal);
        Map<?, ?> probe = (Map<?, ?>) a.get(graal.systems.system.ConnectionTestRuns.ARTIFACT);
        assertThat(probe.get("status")).isEqualTo(200);
        assertThat(probe.get("server")).isEqualTo("nginx");
        assertThat(RunArtifacts.parse("GRAAL_PREVIEW {\"rows\":[]}")).doesNotContainKey(graal.systems.system.ConnectionTestRuns.ARTIFACT);
    }
}
